"""Authenticated management, rejection privacy and durable household invariants."""

import asyncio

from httpx import ASGITransport, AsyncClient
import pytest

from src.main import app
from tests.account_fixtures import TEST_ACCOUNT_PASSWORD
from tests.test_http_commit_boundary import database_state
from tests.test_http_commit_boundary import runtime_http as runtime_http


async def test_only_owner_cannot_be_demoted_or_removed(runtime_http):
    client, engine, admin, _, _ = runtime_http
    response = await client.post(
        "/api/v1/admin/households", headers=admin, json={"name": "Example"}
    )
    assert response.status_code == 201
    home = response.json()
    members = f"/api/v1/admin/households/{home['household_id']}/members"
    owner = home["members"][0]["user_id"]
    other = await client.post(
        "/api/v1/admin/users",
        headers=admin,
        json={"username": "second", "password": TEST_ACCOUNT_PASSWORD},
    )
    assert other.status_code == 201
    second = other.json()["public_id"]

    async def role(user_id, role):
        return await client.put(
            members, headers=admin, json={"user_id": user_id, "role": role}
        )

    before = await database_state(engine)
    for downgrade in ("member", "admin"):
        denied = await role(owner, downgrade)
        assert denied.status_code == 409
    assert (await client.delete(f"{members}/{owner}", headers=admin)).status_code == 409
    assert await database_state(engine) == before
    assert (await role(second, "owner")).status_code == 200
    assert (await role(owner, "admin")).status_code == 200
    assert (await role(second, "member")).status_code == 409
    assert (await role(owner, "owner")).status_code == 200
    # A stale SQLite snapshot must retry the request, never remove both owners.
    outcomes = await asyncio.gather(role(owner, "member"), role(second, "member"))
    assert sorted(r.status_code for r in outcomes) in ([200, 409], [200, 503])
    for result in outcomes:
        if result.status_code == 503:
            assert result.json()["detail"]["code"] == "DATABASE_BUSY"
    stored = (await client.get("/api/v1/admin/households", headers=admin)).json()[0]
    assert (
        sum(m["role"] == "owner" and m["status"] == "active" for m in stored["members"])
        == 1
    )


@pytest.mark.parametrize("root", ["", "/proxy"])
async def test_sensitive_account_validation_is_redacted_and_not_cacheable(
    runtime_http, root
):
    _, _, admin, _, _ = runtime_http
    transport = ASGITransport(app=app, root_path=root)
    async with AsyncClient(
        transport=transport, base_url=f"http://test{root}/"
    ) as client:
        for path, payload in [
            ("auth/login", {"password": "private"}),
            ("auth/refresh", {"refresh_token": {"private": "value"}}),
            ("admin/users", {"username": "a", "password": "private"}),
            ("admin/users/1/reset-password", {"new_password": "private"}),
        ]:
            response = await client.post("api/v1/" + path, headers=admin, json=payload)
            assert response.status_code == 422
            assert "private" not in response.text
            assert response.json()["detail"][0]["type"] == "invalid_request"
            assert response.headers["cache-control"] == "private, no-store"
        login = await client.post(
            "api/v1/auth/login",
            json={"username": "commit-owner", "password": TEST_ACCOUNT_PASSWORD},
        )
        assert login.status_code == 200
        assert login.headers["cache-control"] == "private, no-store"
        assert (await client.get("api/v2/system/identity")).headers[
            "cache-control"
        ] == "private, no-store"


async def test_disable_and_reset_never_revive_access_or_refresh(runtime_http):
    client, _, admin, _, _ = runtime_http
    credentials = dict(username="member", password=TEST_ACCOUNT_PASSWORD)
    account = await client.post("/api/v1/admin/users", headers=admin, json=credentials)
    assert account.status_code == 201
    path = f"/api/v1/admin/users/{account.json()['id']}"
    for step in ("disable", "reset"):
        login = await client.post("/api/v1/auth/login", json=credentials)
        assert login.status_code == 200
        pair = login.json()
        if step == "disable":
            for enabled in (False, True):
                result = await client.put(
                    path + "/status", headers=admin, json={"is_active": enabled}
                )
                assert result.status_code == 200
        else:
            result = await client.post(
                path + "/reset-password",
                headers=admin,
                json={"new_password": TEST_ACCOUNT_PASSWORD},
            )
            assert result.status_code == 200
        access = await client.get(
            "/api/v1/auth/users/me",
            headers={"Authorization": "Bearer " + pair["access_token"]},
        )
        refresh = await client.post(
            "/api/v1/auth/refresh", json={"refresh_token": pair["refresh_token"]}
        )
        assert access.status_code == refresh.status_code == 401


async def test_ambiguous_management_fields_do_not_change_accounts(runtime_http):
    client, engine, admin, _, _ = runtime_http
    before = await database_state(engine)
    for raw in (
        b'{"is_admin":false,"is_admin":true}',
        b'{"is_admin":"true"}',
        b'{"is_admin":1}',
        b'{"owner_id":7}',
    ):
        response = await client.post(
            "/api/v1/admin/users",
            headers=admin | {"content-type": "application/json"},
            content=b'{"username":"candidate","password":"private-fixture",' + raw[1:],
        )
        assert response.status_code == 422
        assert "private-fixture" not in response.text
    login = await client.post(
        "/api/v1/auth/login",
        headers={"content-type": "application/json"},
        content=b'{"username":"commit-owner","password":"private","password":"other"}',
    )
    assert login.status_code == 422
    assert "private" not in login.text
    assert await database_state(engine) == before
