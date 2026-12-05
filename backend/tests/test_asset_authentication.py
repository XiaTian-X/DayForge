from datetime import UTC, datetime, timedelta

from fastapi import HTTPException
import pytest
from sqlalchemy import text, update
from sqlalchemy.ext.asyncio import async_sessionmaker

from src.auth.dependencies import authenticate_header
from src.auth.models import User
from src.auth.service import account_token_claims, create_access_token
from src.tokens.models import ApiToken
from src.tokens.service import generate_token, hash_token
from tests.account_fixtures import account_password_hash


@pytest.fixture
async def credentials(runtime_engine):
    sessions = async_sessionmaker(runtime_engine, expire_on_commit=False)
    raw = generate_token()
    async with sessions.begin() as session:
        user = User(
            username="asset-authorization", password_hash=account_password_hash()
        )
        session.add(user)
        await session.flush()
        assert user.id is not None
        session.add(
            ApiToken(
                user_id=user.id,
                name="asset-probe",
                token_hash=hash_token(raw),
                prefix=raw[:11],
            )
        )
        access = create_access_token(await account_token_claims(user, session))
    return sessions, {"jwt": "Bearer " + access, "api": "Token " + raw}, user.id


async def test_initial_auth_is_read_only_and_an_independent_writer_is_not_held(
    credentials,
):
    sessions, headers, owner = credentials
    async with sessions() as reading:
        user = await authenticate_header(headers["jwt"], reading)
        assert user.id == owner
        assert not reading.dirty
        assert (
            await reading.execute(text("SELECT last_used_at FROM api_tokens"))
        ).scalar_one() is None
        # Real concurrent SQLite connection: auth must not hold a writer lock.
        async with sessions.begin() as writer:
            await writer.execute(
                text("UPDATE users SET auth_version=auth_version+1 WHERE id=:owner"),
                {"owner": owner},
            )
    async with sessions() as fresh:
        assert (
            await fresh.execute(text("SELECT last_used_at FROM api_tokens"))
        ).scalar_one() is None


@pytest.mark.parametrize("change", ["inactive", "status", "credential"])
async def test_fresh_authorization_rejects_changes_during_file_stage(
    credentials, change
):
    sessions, headers, owner = credentials
    async with sessions() as initial:
        old_user = await authenticate_header(headers["jwt"], initial)
        assert old_user.id == owner
    async with sessions.begin() as writer:
        statement = {
            "inactive": "UPDATE users SET is_active=0 WHERE id=:owner",
            "status": "UPDATE users SET status='disabled' WHERE id=:owner",
            "credential": "UPDATE users SET auth_version=auth_version+1 WHERE id=:owner",
        }[change]
        await writer.execute(text(statement), {"owner": owner})
    # The old ORM object is intentionally still active: it cannot authorize.
    assert old_user.is_active and old_user.status == "active"
    async with sessions.begin() as final:
        with pytest.raises(HTTPException) as caught:
            await authenticate_header(headers["jwt"], final)
        assert caught.value.status_code == 401


async def test_legacy_token_rejected_before_and_after_expiration(credentials):
    sessions, headers, _ = credentials
    async with sessions() as initial:
        with pytest.raises(HTTPException) as denied:
            await authenticate_header(headers["api"], initial)
        assert denied.value.status_code == 401
    async with sessions.begin() as writer:
        await writer.execute(
            update(ApiToken).values(expires_at=datetime.now(UTC) - timedelta(days=1))
        )
    async with sessions() as final:
        with pytest.raises(HTTPException) as caught:
            await authenticate_header(headers["api"], final)
        assert caught.value.status_code == 401


@pytest.mark.parametrize("field", ["sync_epoch", "instance_uuid"])
async def test_jwt_restore_scope_is_rechecked_after_file_stage(credentials, field):
    from uuid import uuid4

    sessions, headers, _ = credentials
    async with sessions() as initial:
        await authenticate_header(headers["jwt"], initial)
    async with sessions.begin() as writer:
        await writer.execute(
            text(f"UPDATE server_instances SET {field}=:scope"), {"scope": str(uuid4())}
        )
    async with sessions() as final:
        with pytest.raises(HTTPException) as caught:
            await authenticate_header(headers["jwt"], final)
        assert caught.value.status_code == 401


async def test_denied_legacy_token_never_updates_last_used(credentials):
    sessions, headers, _ = credentials
    async with sessions.begin() as transaction:
        with pytest.raises(HTTPException) as denied:
            await authenticate_header(headers["api"], transaction)
        assert denied.value.status_code == 401
    async with sessions() as check:
        assert (
            await check.execute(text("SELECT last_used_at FROM api_tokens"))
        ).scalar_one() is None
