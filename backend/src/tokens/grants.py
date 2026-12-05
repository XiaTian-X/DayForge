"""Versioned, authenticated grant stored in the existing unbounded hash column.

Only the caller receives the random credential. The indexed verifier is
g1.<sha256(secret)>.<base64url(claims)>.<HMAC>. A legacy server looking for
a bare SHA256 cannot mistake this record for an unrestricted credential.
"""

import base64
from datetime import timedelta
import hmac
import re

from fastapi import Header, HTTPException, Request
from pydantic import Field
from sqlalchemy.ext.asyncio import AsyncSession
from sqlmodel import col, select

from src.auth.models import User
from src.config import settings
from src.time_utils import utc_now, as_utc
from src.tokens.models import ApiToken
from src.tokens.schemas import (
    Scope,
    Target,
    TokenCreate,
    TokenListResponse,
    TokenResponse,
)
from src.tokens.service import (
    generate_token,
    get_token_prefix,
    hash_token,
    verify_token_expiry,
)
from src.v2.contract_types import PublicId
from src.v2.device_service import FACT_CAPABILITY, capabilities_for_device
from src.v2.errors import DomainError
from src.v2.models import ClientDevice, ServerInstance, TrackedMetric
from src.v2.protocol_admission import require_next_protocol


class Grant(Target):
    scope: Scope
    owner: PublicId
    auth_version: int
    instance: PublicId
    epoch: PublicId
    capability_revision: int = Field(ge=1)
    expiry: str


def _mac(message: str) -> str:
    return hmac.digest(
        settings.JWT_SECRET_KEY.encode(),
        b"DayForge/token-grant/v1\0" + message.encode("ascii"),
        "sha256",
    ).hex()


def _seal(raw: str, grant: Grant) -> str:
    encoded = base64.urlsafe_b64encode(grant.model_dump_json().encode()).decode("ascii")
    message = f"g1.{hash_token(raw)}.{encoded}"
    return message + "." + _mac(message)


def _open(row: ApiToken) -> Grant | None:
    if len(row.token_hash) > 2048 or row.expires_at is None:
        return None
    match = re.fullmatch(
        r"(g1\.[a-f0-9]{64}\.([A-Za-z0-9_-]+={0,2}))\.([a-f0-9]{64})", row.token_hash
    )
    if match is None or not hmac.compare_digest(match[3], _mac(match[1])):
        return None
    try:
        grant = Grant.model_validate_json(base64.urlsafe_b64decode(match[2]))
    except ValueError:
        return None
    if as_utc(row.expires_at).isoformat() != grant.expiry:
        return None
    return grant


async def _target(
    session: AsyncSession, user: User, target: Target
) -> tuple[ClientDevice, TrackedMetric] | None:
    if not user.is_active or user.status != "active":
        return None
    try:
        device = await require_next_protocol(session, user, target.device_id, ("5",))
    except DomainError:
        return None
    expected = "hardware" if target.source_type == "smart_device" else "automation"
    caps, _ = await capabilities_for_device(session, device)
    if device.device_class != expected or FACT_CAPABILITY not in caps:
        return None
    metric = (
        await session.execute(
            select(TrackedMetric)
            .where(
                col(TrackedMetric.owner_user_id) == user.id,
                col(TrackedMetric.public_id) == target.metric_uuid,
                col(TrackedMetric.deleted_at).is_(None),
                col(TrackedMetric.status) == "active",
            )
            .execution_options(populate_existing=True)
        )
    ).scalar_one_or_none()
    return (device, metric) if metric is not None else None


async def _current(
    session: AsyncSession, row: ApiToken, grant: Grant
) -> tuple[User, TrackedMetric] | None:
    user = await session.get(User, row.user_id, populate_existing=True)
    server = await session.get(ServerInstance, 1, populate_existing=True)
    if (
        user is None
        or server is None
        or user.public_id != grant.owner
        or user.auth_version != grant.auth_version
        or server.instance_uuid != grant.instance
        or server.sync_epoch != grant.epoch
    ):
        return None
    pair = await _target(session, user, grant)
    if pair is None or pair[0].capability_revision != grant.capability_revision:
        return None
    if not verify_token_expiry(row.expires_at, now=utc_now()):
        return None
    return user, pair[1]


def _view(row: ApiToken, grant: Grant | None, active: bool) -> TokenListResponse:
    public = TokenListResponse.model_validate(row)
    if grant is None:
        return public
    return public.model_copy(
        update=dict(
            active=active,
            scope=grant.scope,
            device_id=grant.device_id,
            metric_uuid=grant.metric_uuid,
            source_type=grant.source_type,
        )
    )


async def describe(session: AsyncSession, owner: int) -> list[TokenListResponse]:
    rows = (
        (await session.execute(select(ApiToken).where(ApiToken.user_id == owner)))
        .scalars()
        .all()
    )
    output = []
    account = await session.get(User, owner)
    for row in rows:
        grant = _open(row)
        if grant is not None and (account is None or grant.owner != account.public_id):
            grant = None
        active = grant is not None and await _current(session, row, grant) is not None
        output.append(_view(row, grant, active))
    return output


async def issue(session: AsyncSession, user: User, body: TokenCreate) -> TokenResponse:
    pair = await _target(session, user, body)
    server = await session.get(ServerInstance, 1)
    if pair is None or server is None or user.id is None:
        raise HTTPException(403, detail={"code": "TOKEN_TARGET_UNAVAILABLE"})
    now = utc_now()
    expiry = now + timedelta(days=body.expires_in_days)
    grant = Grant(
        scope="metric_observation.append",
        device_id=body.device_id,
        metric_uuid=body.metric_uuid,
        source_type=body.source_type,
        owner=user.public_id,
        auth_version=user.auth_version,
        instance=server.instance_uuid,
        epoch=server.sync_epoch,
        capability_revision=pair[0].capability_revision,
        expiry=expiry.isoformat(),
    )
    raw = generate_token()
    row = ApiToken(
        user_id=user.id,
        name=body.name,
        prefix=get_token_prefix(raw),
        token_hash=_seal(raw, grant),
        created_at=now,
        expires_at=expiry,
    )
    session.add(row)
    # Validate the generated identity before get_session commits and sends the response.
    await session.flush()
    return TokenResponse(**_view(row, grant, True).model_dump(), token=raw)


def denied() -> HTTPException:
    return HTTPException(
        401, detail={"code": "TOKEN_INVALID"}, headers={"WWW-Authenticate": "Token"}
    )


async def authenticate_append(
    session: AsyncSession, headers: list[str]
) -> tuple[ApiToken, Grant, User, TrackedMetric]:
    if len(headers) != 1 or not re.fullmatch(r"Token df_[0-9a-f]{64}", headers[0]):
        raise denied()
    raw = headers[0][6:]
    start = f"g1.{hash_token(raw)}"
    # '.' immediately precedes '/' in SQLite BINARY collation. A bounded
    # indexed range also lets us reject ambiguous duplicate grants.
    rows = (
        (
            await session.execute(
                select(ApiToken)
                .where(
                    col(ApiToken.token_hash) >= start + ".",
                    col(ApiToken.token_hash) < start + "/",
                )
                .limit(2)
                .execution_options(populate_existing=True)
            )
        )
        .scalars()
        .all()
    )
    if len(rows) != 1 or rows[0].prefix != get_token_prefix(raw):
        raise denied()
    row = rows[0]
    grant = _open(row)
    if grant is None:
        raise denied()
    current = await _current(session, row, grant)
    if current is None:
        raise denied()
    return row, grant, current[0], current[1]


def revocation_precondition(
    request: Request,
    value: str = Header(alias="X-DayForge-Grant-ID", pattern=r"^[0-9a-f]{64}$"),
) -> str:
    if request.headers.getlist("x-dayforge-grant-id") != [value]:
        raise HTTPException(422, detail={"code": "INVALID_GRANT_ID"})
    return value


async def revoke(
    session: AsyncSession, owner: int, token_id: int, expected: str
) -> None:
    row = (
        await session.execute(
            select(ApiToken).where(ApiToken.id == token_id, ApiToken.user_id == owner)
        )
    ).scalar_one_or_none()
    # SQLite may reuse a deleted integer key. A delayed deletion must never
    # affect the replacement, even if the owner and display name are identical.
    if row is None or not hmac.compare_digest(row.revocation_id, expected):
        raise HTTPException(404, detail="Token not found")
    await session.delete(row)
    await session.flush()
