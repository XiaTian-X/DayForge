"""Actual re-login for the isolated runtime_http owner; never re-sign old JWTs."""

from httpx import AsyncClient

from src.auth.service import verify_token
from src.v2.replica_context import PROTOCOL_HEADER, INSTANCE_HEADER, EPOCH_HEADER
from tests.account_fixtures import TEST_ACCOUNT_PASSWORD


def scoped_headers(token: str) -> dict[str, str]:
    # The test client keeps the replica that issued the login, even across restores.
    identity = verify_token(token)
    assert identity is not None and identity["type"] == "access"
    return {
        "Authorization": "Bearer " + token,
        PROTOCOL_HEADER: "5",
        INSTANCE_HEADER: identity["sid"],
        EPOCH_HEADER: identity["epoch"],
    }


async def relogin_runtime_headers(
    client: AsyncClient, headers: dict[str, str]
) -> dict[str, str]:
    assert headers["Authorization"].startswith("Bearer ")
    original = verify_token(headers["Authorization"][7:])
    assert original is not None
    response = await client.post(
        "/api/v2/auth/login",
        json={"username": "commit-owner", "password": TEST_ACCOUNT_PASSWORD},
    )
    assert response.status_code == 200, response.text
    assert response.json()["user_id"] == original["uid"]
    return headers | {"Authorization": "Bearer " + response.json()["access_token"]}
