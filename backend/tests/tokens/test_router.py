"""Tests for user and admin token router endpoints."""

import pytest
from httpx import AsyncClient
from sqlalchemy.ext.asyncio import AsyncSession
from sqlmodel import select

from uuid import UUID
from src.v2.models import ClientDevice, ServerInstance, TrackedMetric
from src.auth.models import User
from src.auth.service import get_password_hash
from src.tokens.models import ApiToken
from src.tokens.service import hash_token


# ── Fixtures ──────────────────────────────────────────────────────────────────


def target(admin=False):
    return dict(
        device_id=str(UUID(int=3 if admin else 1)),
        metric_uuid=str(UUID(int=4 if admin else 2)),
        source_type="smart_device",
        expires_in_days=30,
    )


async def provision(session, user):
    ids = target(user.is_admin)
    server = await session.get(ServerInstance, 1)
    server.protocol_version = 5
    session.add(
        ClientDevice(
            user_id=user.id,
            public_id=ids["device_id"],
            platform="hardware",
            device_class="hardware",
            installation_id="test-scale",
            registered_protocol_version=5,
        )
    )
    session.add(
        TrackedMetric(
            public_id=ids["metric_uuid"],
            owner_user_id=user.id,
            created_by_user_id=user.id,
            name="Weight",
            unit="kg",
        )
    )
    await session.commit()


@pytest.fixture
async def regular_user(async_session: AsyncSession) -> User:
    user = User(
        username="tokenuser",
        email="tokenuser@example.com",
        password_hash=get_password_hash("UserPass123!"),
        is_active=True,
    )
    async_session.add(user)
    await async_session.commit()
    await async_session.refresh(user)
    await provision(async_session, user)
    return user


@pytest.fixture
async def admin_user(async_session: AsyncSession) -> User:
    user = User(
        username="tokenadmin",
        email="tokenadmin@example.com",
        password_hash=get_password_hash("AdminPass123!"),
        is_admin=True,
        is_active=True,
    )
    async_session.add(user)
    await async_session.commit()
    await async_session.refresh(user)
    await provision(async_session, user)
    return user


@pytest.fixture
async def user_token(test_client: AsyncClient, regular_user: User) -> str:
    resp = await test_client.post(
        "/api/v2/auth/login",
        json={"username": "tokenuser", "password": "UserPass123!"},
    )
    assert resp.status_code == 200
    return resp.json()["access_token"]


@pytest.fixture
async def admin_token(test_client: AsyncClient, admin_user: User) -> str:
    resp = await test_client.post(
        "/api/v2/auth/login",
        json={"username": "tokenadmin", "password": "AdminPass123!"},
    )
    assert resp.status_code == 200
    return resp.json()["access_token"]


def auth_header(token: str) -> dict:
    return {"Authorization": f"Bearer {token}"}


# ── User Token Tests (POST/GET/DELETE /auth/tokens) ───────────────────────────


class TestCreateUserToken:
    """Test POST /api/v2/grants"""

    async def test_create_token_returns_201(self, test_client, user_token):
        resp = await test_client.post(
            "/api/v2/grants",
            json={**target(), "name": "my-token"},
            headers=auth_header(user_token),
        )
        assert resp.status_code == 201
        data = resp.json()
        assert data["name"] == "my-token"
        assert data["token"].startswith("df_")
        assert data["prefix"] == data["token"][:11]
        assert "id" in data
        assert "created_at" in data

    async def test_create_token_with_expiry(self, test_client, user_token):
        resp = await test_client.post(
            "/api/v2/grants",
            json={**target(), "name": "expiring", "expires_in_days": 30},
            headers=auth_header(user_token),
        )
        assert resp.status_code == 201
        data = resp.json()
        assert data["expires_at"] is not None

    async def test_expiring_token_cannot_manage_grants_after_sqlite_round_trip(
        self, test_client, user_token
    ):
        create_resp = await test_client.post(
            "/api/v2/grants",
            json={**target(), "name": "e2e-expiring", "expires_in_days": 30},
            headers=auth_header(user_token),
        )
        assert create_resp.status_code == 201

        raw_token = create_resp.json()["token"]
        authenticated_resp = await test_client.get(
            "/api/v2/grants",
            headers={"Authorization": f"Token {raw_token}"},
        )

        assert authenticated_resp.status_code == 401
        rows = await test_client.get("/api/v2/grants", headers=auth_header(user_token))
        assert [token["name"] for token in rows.json()] == ["e2e-expiring"]
        assert rows.json()[0]["active"]

    async def test_create_token_without_expiry(self, test_client, user_token):
        resp = await test_client.post(
            "/api/v2/grants",
            json={
                **{k: v for k, v in target().items() if k != "expires_in_days"},
                "name": "no-expiry",
            },
            headers=auth_header(user_token),
        )
        assert resp.status_code == 422

    async def test_create_token_requires_auth(self, test_client):
        resp = await test_client.post(
            "/api/v2/grants",
            json={**target(), "name": "unauthorized"},
        )
        assert resp.status_code == 401

    async def test_create_token_stores_hash_not_raw(
        self, test_client, user_token, async_session
    ):
        resp = await test_client.post(
            "/api/v2/grants",
            json={**target(), "name": "hashed"},
            headers=auth_header(user_token),
        )
        raw_token = resp.json()["token"]
        token_id = resp.json()["id"]

        result = await async_session.execute(
            select(ApiToken).where(ApiToken.id == token_id)
        )
        stored = result.scalar()
        assert stored.token_hash.startswith("g1." + hash_token(raw_token) + ".")
        assert raw_token not in stored.token_hash

    async def test_create_token_name_too_long(self, test_client, user_token):
        resp = await test_client.post(
            "/api/v2/grants",
            json={**target(), "name": "x" * 101},
            headers=auth_header(user_token),
        )
        assert resp.status_code == 422

    async def test_create_token_empty_name(self, test_client, user_token):
        resp = await test_client.post(
            "/api/v2/grants",
            json={**target(), "name": ""},
            headers=auth_header(user_token),
        )
        assert resp.status_code == 422

    async def test_create_token_invalid_expiry_zero(self, test_client, user_token):
        resp = await test_client.post(
            "/api/v2/grants",
            json={**target(), "name": "bad", "expires_in_days": 0},
            headers=auth_header(user_token),
        )
        assert resp.status_code == 422

    async def test_create_token_invalid_expiry_too_large(self, test_client, user_token):
        resp = await test_client.post(
            "/api/v2/grants",
            json={**target(), "name": "bad", "expires_in_days": 366},
            headers=auth_header(user_token),
        )
        assert resp.status_code == 422


class TestListUserTokens:
    """Test GET /api/v2/grants"""

    async def test_list_returns_empty_initially(self, test_client, user_token):
        resp = await test_client.get(
            "/api/v2/grants",
            headers=auth_header(user_token),
        )
        assert resp.status_code == 200
        assert resp.json() == []

    async def test_list_returns_created_tokens(self, test_client, user_token):
        await test_client.post(
            "/api/v2/grants",
            json={**target(), "name": "t1"},
            headers=auth_header(user_token),
        )
        await test_client.post(
            "/api/v2/grants",
            json={**target(), "name": "t2"},
            headers=auth_header(user_token),
        )
        resp = await test_client.get(
            "/api/v2/grants",
            headers=auth_header(user_token),
        )
        assert resp.status_code == 200
        tokens = resp.json()
        assert len(tokens) == 2
        names = {t["name"] for t in tokens}
        assert names == {"t1", "t2"}

    async def test_list_does_not_expose_raw_token(self, test_client, user_token):
        await test_client.post(
            "/api/v2/grants",
            json={**target(), "name": "secret"},
            headers=auth_header(user_token),
        )
        resp = await test_client.get(
            "/api/v2/grants",
            headers=auth_header(user_token),
        )
        assert len(resp.json()) == 1
        for tok in resp.json():
            assert "token" not in tok

    async def test_list_requires_auth(self, test_client):
        resp = await test_client.get("/api/v2/grants")
        assert resp.status_code == 401

    async def test_list_only_shows_own_tokens(
        self, test_client, user_token, admin_token
    ):
        await test_client.post(
            "/api/v2/grants",
            json={**target(), "name": "user-tok"},
            headers=auth_header(user_token),
        )
        await test_client.post(
            "/api/v2/grants",
            json={**target(True), "name": "admin-tok"},
            headers=auth_header(admin_token),
        )
        resp = await test_client.get(
            "/api/v2/grants",
            headers=auth_header(user_token),
        )
        tokens = resp.json()
        assert len(tokens) == 1
        assert tokens[0]["name"] == "user-tok"


class TestDeleteUserToken:
    """Test DELETE /api/v2/grants/{token_id}"""

    async def test_delete_own_token(self, test_client, user_token):
        create_resp = await test_client.post(
            "/api/v2/grants",
            json={**target(), "name": "to-delete"},
            headers=auth_header(user_token),
        )
        token_id = create_resp.json()["id"]

        del_resp = await test_client.delete(
            f"/api/v2/grants/{token_id}",
            headers=auth_header(user_token)
            | {"X-DayForge-Grant-ID": create_resp.json()["revocation_id"]},
        )
        assert del_resp.status_code == 204

        # Verify gone
        list_resp = await test_client.get(
            "/api/v2/grants",
            headers=auth_header(user_token),
        )
        assert len(list_resp.json()) == 0

    async def test_delete_nonexistent_returns_404(self, test_client, user_token):
        resp = await test_client.delete(
            "/api/v2/grants/99999",
            headers=auth_header(user_token) | {"X-DayForge-Grant-ID": "0" * 64},
        )
        assert resp.status_code == 404

    async def test_delete_other_users_token_returns_404(
        self, test_client, user_token, admin_token
    ):
        create_resp = await test_client.post(
            "/api/v2/grants",
            json={**target(True), "name": "admin-owned"},
            headers=auth_header(admin_token),
        )
        token_id = create_resp.json()["id"]

        resp = await test_client.delete(
            f"/api/v2/grants/{token_id}",
            headers=auth_header(user_token)
            | {"X-DayForge-Grant-ID": create_resp.json()["revocation_id"]},
        )
        assert resp.status_code == 404

    async def test_delete_requires_auth(self, test_client):
        resp = await test_client.delete("/api/v2/grants/1")
        assert resp.status_code == 401


# ── Admin Token Tests (POST/GET/DELETE /admin/users/{uid}/grants) ─────────────


@pytest.mark.parametrize("actor", ["admin", "self", "anonymous", "unknown"])
async def test_no_admin_mint_endpoint(
    test_client, admin_token, user_token, regular_user, actor
):
    headers = (
        {}
        if actor == "anonymous"
        else auth_header(user_token if actor == "self" else admin_token)
    )
    owner = (
        "11111111-1111-4111-8111-111111111111"
        if actor == "unknown"
        else regular_user.public_id
    )
    result = await test_client.post(
        f"/api/v2/admin/users/{owner}/grants",
        json=dict(target(), name="forbidden"),
        headers=headers,
    )
    assert result.status_code == 405
    assert (
        await test_client.get("/api/v2/grants", headers=auth_header(user_token))
    ).json() == []


class TestAdminListTokens:
    """Test GET /api/v2/admin/users/{user_uuid}/grants"""

    async def test_admin_lists_user_tokens(
        self, test_client, admin_token, user_token, regular_user
    ):
        # User creates a token
        await test_client.post(
            "/api/v2/grants",
            json={**target(), "name": "my-api-key"},
            headers=auth_header(user_token),
        )
        # Admin lists that user's tokens
        resp = await test_client.get(
            f"/api/v2/admin/users/{regular_user.public_id}/grants",
            headers=auth_header(admin_token),
        )
        assert resp.status_code == 200
        tokens = resp.json()
        assert len(tokens) == 1
        assert tokens[0]["name"] == "my-api-key"

    async def test_admin_list_does_not_expose_raw_token(
        self, test_client, admin_token, user_token, regular_user
    ):
        await test_client.post(
            "/api/v2/grants",
            json={**target(), "name": "key"},
            headers=auth_header(user_token),
        )
        resp = await test_client.get(
            f"/api/v2/admin/users/{regular_user.public_id}/grants",
            headers=auth_header(admin_token),
        )
        assert len(resp.json()) == 1
        for tok in resp.json():
            assert "token" not in tok

    async def test_admin_list_requires_admin(
        self, test_client, user_token, regular_user
    ):
        resp = await test_client.get(
            f"/api/v2/admin/users/{regular_user.public_id}/grants",
            headers=auth_header(user_token),
        )
        assert resp.status_code == 403

    async def test_admin_list_requires_auth(self, test_client, regular_user):
        resp = await test_client.get(
            f"/api/v2/admin/users/{regular_user.public_id}/grants",
        )
        assert resp.status_code == 401


class TestAdminDeleteToken:
    """Test DELETE /api/v2/admin/users/{user_uuid}/grants/{token_id}"""

    async def test_admin_deletes_user_token(
        self, test_client, admin_token, user_token, regular_user
    ):
        create_resp = await test_client.post(
            "/api/v2/grants",
            json={**target(), "name": "delete-me"},
            headers=auth_header(user_token),
        )
        token_id = create_resp.json()["id"]

        del_resp = await test_client.delete(
            f"/api/v2/admin/users/{regular_user.public_id}/grants/{token_id}",
            headers=auth_header(admin_token)
            | {"X-DayForge-Grant-ID": create_resp.json()["revocation_id"]},
        )
        assert del_resp.status_code == 204

    async def test_admin_delete_nonexistent_returns_404(
        self, test_client, admin_token, regular_user
    ):
        resp = await test_client.delete(
            f"/api/v2/admin/users/{regular_user.public_id}/grants/99999",
            headers=auth_header(admin_token) | {"X-DayForge-Grant-ID": "0" * 64},
        )
        assert resp.status_code == 404

    async def test_admin_delete_requires_admin(
        self, test_client, user_token, regular_user
    ):
        resp = await test_client.delete(
            f"/api/v2/admin/users/{regular_user.public_id}/grants/1",
            headers=auth_header(user_token),
        )
        assert resp.status_code == 403

    async def test_admin_delete_requires_auth(self, test_client, regular_user):
        resp = await test_client.delete(
            f"/api/v2/admin/users/{regular_user.public_id}/grants/1",
        )
        assert resp.status_code == 401


async def test_admin_grant_revoke_binds_public_owner_and_preserves_absent_owner_semantics(
    test_client, user_token, admin_token, regular_user, admin_user
):
    minted = await test_client.post(
        "/api/v2/grants",
        json={**target(), "name": "stable-owner"},
        headers=auth_header(user_token),
    )
    assert minted.status_code == 201
    grant = minted.json()
    headers = auth_header(admin_token) | {"X-DayForge-Grant-ID": grant["revocation_id"]}
    admin_path = "/api/v2/admin/users"
    for wrong_owner, expected in [
        (admin_user.public_id, 404),
        ("00000000-0000-4000-8000-000000000002", 404),
        (regular_user.id, 422),
    ]:
        path = f"{admin_path}/{wrong_owner}/grants"
        listing = await test_client.get(path, headers=headers)
        if expected == 404:
            assert listing.status_code == 200 and listing.json() == []
        else:
            assert listing.status_code == expected
        result = await test_client.delete(f"{path}/{grant['id']}", headers=headers)
        assert result.status_code == expected
        if expected == 404:
            assert result.json()["detail"] == "Token not found"
    correct = f"{admin_path}/{regular_user.public_id}/grants"
    assert [
        row["revocation_id"]
        for row in (await test_client.get(correct, headers=headers)).json()
    ] == [grant["revocation_id"]]
    assert (
        await test_client.delete(f"{correct}/{grant['id']}", headers=headers)
    ).status_code == 204
