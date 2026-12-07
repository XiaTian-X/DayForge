"""JWT smoke acceptance over real TCP, with an owned server and temporary data."""

from contextlib import contextmanager
import os
from pathlib import Path
import secrets
import socket
import ssl
import subprocess
import sys
import time
from urllib.error import URLError
from urllib.request import urlopen
from uuid import uuid4

import jwt
from httpx import Client

from scripts.sync_acceptance_fixture import AcceptanceClient
from src.v2.challenge_round import initial_round_head
from src.v2.replica_context import PROTOCOL_HEADER, INSTANCE_HEADER, EPOCH_HEADER
from tests.test_next_structural_sync import node
from src.config import Settings
from src.storage.first_release import initialize_instance


@contextmanager
def isolated_server(
    tmp_path,
    *,
    asset_root=None,
    database=None,
    credentials=None,
    tls_directory=None,
    expected_instance_id=None,
    expected_epoch=None,
):
    # Optional paths/credentials are exclusively owned pytest fixtures. Reopen
    # an actual restored DB with the SAME key to prove epoch/identity rejection,
    # rather than accidentally rejecting every old JWT through a key change.
    key, password = (
        credentials
        if credentials is not None
        else (secrets.token_urlsafe(48), secrets.token_urlsafe(24))
    )
    if database is None:
        database = tmp_path / "jwt-acceptance.sqlite"
        asset_root = asset_root if asset_root is not None else tmp_path / "assets"
        instance = initialize_instance(
            database,
            asset_root,
            admin_username="jwt_acceptance_admin",
            admin_password=password,
        )
        expected_instance_id, expected_epoch = (
            instance.server_instance_id,
            instance.sync_epoch,
        )
    elif None in (asset_root, expected_instance_id, expected_epoch):
        raise ValueError(
            "Owned server requires its captured instance, epoch and asset root"
        )
    setting_names = {name.casefold() for name in Settings.model_fields}
    environment = {
        name: value
        for name, value in os.environ.items()
        if name.casefold() not in setting_names
        and not name.upper().startswith("UVICORN_")
        and name.casefold() != "web_concurrency"
    }
    environment.update(
        ENVIRONMENT="production",
        SQLITE_DB_PATH=str(database),
        JWT_SECRET_KEY=key,
        JWT_ALGORITHM="HS256",
        DAYFORGE_EXPECTED_INSTANCE_ID=expected_instance_id,
        DAYFORGE_EXPECTED_SYNC_EPOCH=expected_epoch,
        ASSET_ROOT=str(asset_root),
        PYTHONPATH=str(Path(__file__).resolve().parents[1]),
    )
    # Pass an already-bound loopback socket, avoiding a free-port race. The
    # child owns only this test's fresh DB; its cwd cannot load the project .env.
    with socket.socket() as listener, (tmp_path / "server.log").open("wb") as log:
        listener.bind(("127.0.0.1", 0))
        listener.listen()
        scheme = "http" if tls_directory is None else "https"
        context = (
            ssl.create_default_context(cafile=tls_directory / "ca.pem")
            if tls_directory is not None
            else None
        )
        certificate_flags = (
            [
                "--ssl-certfile",
                str(tls_directory / "server.pem"),
                "--ssl-keyfile",
                str(tls_directory / "server-key.pem"),
            ]
            if tls_directory is not None
            else []
        )
        client = AcceptanceClient(
            f"{scheme}://127.0.0.1:{listener.getsockname()[1]}", ssl_context=context
        )
        process = subprocess.Popen(
            [
                sys.executable,
                "-m",
                "uvicorn",
                "src.main:app",
                "--fd",
                str(listener.fileno()),
                "--workers",
                "1",
                "--lifespan",
                "on",
                "--no-access-log",
                *certificate_flags,
            ],
            cwd=tmp_path,
            env=environment,
            pass_fds=(listener.fileno(),),
            stdout=log,
            stderr=log,
        )
        try:
            deadline = time.monotonic() + 30
            while True:
                if process.poll() is not None:
                    raise AssertionError("isolated JWT server exited before readiness")
                try:
                    # A short timeout bounds startup polling even though the
                    # acceptance client's normal requests allow ten seconds.
                    with urlopen(
                        client.base_url + "/health", timeout=0.2, context=context
                    ) as response:
                        assert response.status == 200
                    break
                except (URLError, TimeoutError):
                    if time.monotonic() >= deadline:
                        raise AssertionError("isolated JWT server was not ready")
                    time.sleep(0.05)
            identity = client.request("GET", "/api/v2/system/identity")
            assert identity["server_instance_id"] == expected_instance_id
            assert identity["sync_epoch"] == expected_epoch
            assert identity["protocol_version"] == 5
            assert "dayforge_first_release_v1" in identity["capabilities"]
            yield client, key, password
        finally:
            process.terminate()
            try:
                process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=10)
                raise AssertionError("isolated JWT server did not shut down normally")


def register_tcp_device(client: Client, token: str, installation: str):
    identity_response = client.get("/api/v2/system/identity")
    identity_response.raise_for_status()
    identity = identity_response.json()
    assert (
        identity["protocol_version"] == 5
        and "dayforge_first_release_v1" in identity["capabilities"]
    )
    headers = {
        "Authorization": "Bearer " + token,
        PROTOCOL_HEADER: "5",
        INSTANCE_HEADER: identity["server_instance_id"],
        EPOCH_HEADER: identity["sync_epoch"],
    }
    registered = client.post(
        "/api/v2/devices/register",
        headers=headers,
        json={
            "installation_id": installation,
            "protocol_version": 5,
            "challenge_contract": 1,
            "platform": "android",
            "device_class": "interactive",
        },
    )
    registered.raise_for_status()
    return registered.json()["device_id"], headers


def test_real_server_login_refresh_sync_replay_isolation_and_bad_claims(
    tmp_path, monkeypatch
):
    # A developer's server flags must not spawn workers/reload supervisors,
    # disable startup or load a deployment env file into this isolated test.
    monkeypatch.setenv("WEB_CONCURRENCY", "2")
    monkeypatch.setenv("UVICORN_RELOAD", "true")
    monkeypatch.setenv("UVICORN_LIFESPAN", "off")
    monkeypatch.setenv("UVICORN_ENV_FILE", str(tmp_path / "must-not-load.env"))
    with (
        isolated_server(tmp_path) as (client, key, password),
        Client(base_url=client.base_url) as api,
    ):
        admin = client.login("jwt_acceptance_admin", password)
        refreshed = client.request(
            "POST",
            "/api/v2/auth/refresh",
            payload={"refresh_token": admin["refresh_token"]},
        )
        assert refreshed["user_id"] == admin["user_id"]
        token = refreshed["access_token"]
        me = client.request("GET", "/api/v2/me", token=token)
        assert me["public_id"] == admin["user_id"]
        device, headers = register_tcp_device(api, token, "jwt-tcp-writer")
        query = {"device_id": device, "challenge_contract": "1"}
        snapshot_response = api.get(
            "/api/v2/sync/rounds/bootstrap", params=query, headers=headers
        )
        snapshot_response.raise_for_status()
        snapshot = snapshot_response.json()
        assert snapshot["changes"] == []
        entity = str(uuid4())
        operation = {
            "operation_id": str(uuid4()),
            "entity_type": "plan_node",
            "entity_uuid": entity,
            "action": "upsert",
            "base_revision": None,
            "payload": node(title="JWT acceptance habit"),
        }

        def push(item):
            response = api.post(
                "/api/v2/sync/rounds/push",
                headers=headers,
                json={
                    "challenge_contract": 1,
                    "device_id": device,
                    "operations": [item],
                    "contexts": [
                        {
                            "source_uuid": item["operation_id"],
                            "head": initial_round_head(entity).model_dump(mode="json"),
                        }
                    ],
                },
            )
            response.raise_for_status()
            return response.json()["results"][0]

        created = push(operation)
        assert created["status"] == "applied" and created["revision"] == 1
        assert push(operation)["status"] == "already_applied"
        updated = push(
            operation
            | {
                "operation_id": str(uuid4()),
                "base_revision": 1,
                "payload": node(title="JWT acceptance updated"),
            }
        )
        assert updated["status"] == "applied" and updated["revision"] == 2
        deleted = push(
            operation
            | {
                "operation_id": str(uuid4()),
                "base_revision": 2,
                "action": "delete",
                "payload": {},
            }
        )
        assert deleted["status"] == "applied" and deleted["revision"] == 3
        changes = api.get(
            "/api/v2/sync/rounds/changes",
            headers=headers,
            params=query | {"cursor": snapshot["next_cursor"]},
        )
        changes.raise_for_status()
        delta = changes.json()
        assert [
            (change["operation"], change["revision"]) for change in delta["changes"]
        ] == [
            ("upsert", 1),
            ("upsert", 2),
            ("delete", 3),
        ]
        assert {change["entity_uuid"] for change in delta["changes"]} == {entity}

        member_password = secrets.token_urlsafe(24)
        client.request(
            "POST",
            "/api/v2/admin/users",
            token=token,
            expected=(201,),
            payload={
                "username": "jwt_acceptance_member",
                "password": member_password,
                "is_admin": False,
            },
        )
        member = client.login("jwt_acceptance_member", member_password)
        member_device, member_headers = register_tcp_device(
            api, member["access_token"], "jwt-tcp-member"
        )
        member_response = api.get(
            "/api/v2/sync/rounds/changes",
            headers=member_headers,
            params={"device_id": member_device, "cursor": 0, "challenge_contract": "1"},
        )
        member_response.raise_for_status()
        isolated = member_response.json()
        assert isolated["changes"] == []

        for kind in ("access", "refresh"):
            claims = jwt.decode(token, key, algorithms=["HS256"]) | {
                "type": kind,
                "exp": 2524608000,
            }
            missing_exp = claims.copy()
            del missing_exp["exp"]
            for malformed in (
                missing_exp,
                claims | {"exp": None},
                claims | {"exp": float("inf")},
                claims | {"ver": True},
                claims | {"sub": str(2**63)},
            ):
                bad = jwt.encode(malformed, key, algorithm="HS256")
                if kind == "access":
                    body = client.request(
                        "GET",
                        "/api/v2/me",
                        token=bad,
                        expected=(401,),
                    )
                    assert body == {"detail": "Could not validate credentials"}
                else:
                    body = client.request(
                        "POST",
                        "/api/v2/auth/refresh",
                        expected=(401,),
                        payload={"refresh_token": bad},
                    )
                    assert body == {"detail": "Invalid refresh token"}
        # Rejection did not invalidate healthy sessions or take the server down.
        assert client.request("GET", "/health") == {"status": "ok"}
        assert client.request("GET", "/api/v2/me", token=token) == me
