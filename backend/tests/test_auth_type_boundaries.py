"""Behavior contracts for authentication and database-to-response type boundaries."""

from datetime import timedelta
from unittest.mock import AsyncMock
from uuid import UUID

import pytest
from pydantic import ValidationError

from src.auth.models import User
from src.auth.router import _token_response
from src.auth.service import (
    account_token_claims,
    create_access_token,
    create_refresh_token,
    verify_token,
)
from src.time_utils import utc_now
from src.tokens.models import ApiToken
from src.tokens.grants import issue
from src.v2.models import ClientDevice, ServerInstance
from src.tokens.schemas import TokenCreate
from src.tokens.service import hash_token
from tests.account_fixtures import account_password_hash


@pytest.mark.parametrize(
    "public_id",
    [
        "abcdef12-3456-4789-abcd-123456789012",
        "ABCDEF12-3456-4789-ABCD-123456789012",
        "abcdef1234564789abcd123456789012",
    ],
)
async def test_auth_response_validates_uuid_without_changing_internal_jwt_subject(
    public_id, async_session
):
    user = User(
        id=17,
        public_id=public_id,
        username="boundary",
        password_hash="unused",
        auth_version=4,
    )
    response = await _token_response(user, async_session)
    assert response.user_id == UUID(public_id)
    assert response.model_dump(mode="json")["user_id"] == str(UUID(public_id))
    for token, kind in [
        (response.access_token, "access"),
        (response.refresh_token, "refresh"),
    ]:
        payload = verify_token(token)
        assert payload is not None
        assert payload["sub"] == "17"
        assert payload["ver"] == 4
        assert payload["uid"] == public_id
        assert UUID(payload["sid"])
        assert UUID(payload["epoch"])
        assert payload["type"] == kind


@pytest.mark.parametrize("public_id", ["not-a-uuid", ""])
async def test_auth_response_rejects_invalid_stored_uuid(public_id, async_session):
    user = User(id=17, public_id=public_id, username="boundary", password_hash="unused")
    with pytest.raises(ValidationError) as error:
        await _token_response(user, async_session)
    assert error.value.errors()[0]["loc"] == ("user_id",)
    assert error.value.errors()[0]["type"] == "uuid_parsing"


@pytest.mark.parametrize("assigned_id", [None, 91])
async def test_token_response_requires_generated_id_before_outer_commit(
    assigned_id, monkeypatch
):
    user = User(id=17, username="boundary", password_hash="unused")
    session = AsyncMock()
    session.get.return_value = ServerInstance(protocol_version=5)
    assert user.id is not None
    device = ClientDevice(
        user_id=user.id,
        public_id=str(UUID(int=1)),
        installation_id="token-boundary",
        platform="service",
        device_class="automation",
        registered_protocol_version=5,
        capability_revision=1,
    )
    monkeypatch.setattr(
        "src.tokens.grants._target", AsyncMock(return_value=(device, object()))
    )
    rows: list[ApiToken] = []
    session.add = rows.append

    async def flush():
        rows[0].id = assigned_id

    session.flush.side_effect = flush
    body = TokenCreate(
        name="boundary",
        device_id=device.public_id,
        metric_uuid=str(UUID(int=2)),
        source_type="automation",
        expires_in_days=1,
    )
    if assigned_id is None:
        with pytest.raises(ValidationError) as error:
            await issue(session, user, body)
        assert error.value.errors()[0]["loc"] == ("id",)
        assert error.value.errors()[0]["type"] == "int_type"
    else:
        response = await issue(session, user, body)
        assert response.id == assigned_id and response.name == "boundary"
        assert response.prefix == response.token[:11]
        assert response.expires_at is not None
        assert response.model_dump(mode="json")["created_at"].endswith("Z")
    session.flush.assert_awaited_once()
    session.commit.assert_not_awaited()


@pytest.mark.parametrize("state", ["active", "inactive", "disabled"])
async def test_jwt_refresh_require_active_account_and_legacy_api_token_always_denied(
    test_client, async_session, state
):
    user = User(
        id=17,
        username="boundary",
        password_hash=account_password_hash(),
        is_active=state != "inactive",
        status="disabled" if state == "disabled" else "active",
        auth_version=4,
    )
    async_session.add(user)
    await async_session.flush()
    assert user.id is not None
    raw_token = "df_synthetic_auth_boundary_only"
    token = ApiToken(
        id=91,
        user_id=user.id,
        name="boundary",
        token_hash=hash_token(raw_token),
        prefix=raw_token[:11],
    )
    async_session.add(token)
    await async_session.commit()
    claims = await account_token_claims(user, async_session)
    expected = 200 if state == "active" else 401
    for credentials in [f"Bearer {create_access_token(claims)}", f"Token {raw_token}"]:
        response = await test_client.get(
            "/api/v2/me", headers={"Authorization": credentials}
        )
        wanted = expected if credentials.startswith("Bearer ") else 401
        assert response.status_code == wanted
        if wanted == 200:
            assert "id" not in response.json()
            assert response.json()["public_id"] == user.public_id
            assert "password_hash" not in response.json()
        else:
            assert response.headers["www-authenticate"] == "Bearer"
    refreshed = await test_client.post(
        "/api/v2/auth/refresh", json={"refresh_token": create_refresh_token(claims)}
    )
    assert refreshed.status_code == expected
    if expected == 200:
        assert refreshed.json()["user_id"] == user.public_id


async def test_expired_api_token_is_rejected_without_updating_last_used(
    test_client, async_session
):
    user = User(username="expired-boundary", password_hash=account_password_hash())
    async_session.add(user)
    await async_session.flush()
    assert user.id is not None
    raw_token = "df_synthetic_expired_boundary_only"
    token = ApiToken(
        user_id=user.id,
        name="expired",
        token_hash=hash_token(raw_token),
        prefix=raw_token[:11],
        expires_at=utc_now() - timedelta(days=1),
    )
    async_session.add(token)
    await async_session.commit()
    response = await test_client.get(
        "/api/v2/me", headers={"Authorization": f"Token {raw_token}"}
    )
    assert response.status_code == 401
    await async_session.refresh(token)
    assert token.last_used_at is None
