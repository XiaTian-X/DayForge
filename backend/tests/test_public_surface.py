"""Pin the effective router tree (including hidden routes), not just exported OpenAPI."""

from pathlib import Path
import re
import asyncio
from types import SimpleNamespace
from typing import Any

from fastapi.routing import iter_route_contexts
from sqlalchemy.ext.asyncio import async_sessionmaker

from src.auth.models import User
from src.main import app
from tests.account_fixtures import TEST_ACCOUNT_PASSWORD, account_password_hash
from tests.test_http_commit_boundary import database_state, runtime_http as runtime_http
from tests.test_v5_production_sync import production_v5 as production_v5
from tests.tokens.test_observation_grants import issue, setup_grant

MANIFEST = Path(__file__).parent / "fixtures" / "http-access.md"
PUBLIC = {
    "/",
    "/health",
    "/api/v2/system/identity",
    "/openapi.json",
    "/docs",
    "/docs/oauth2-redirect",
    "/redoc",
}


def dependencies(node: Any) -> str:
    fn = node.call
    name = getattr(fn, "__name__", type(fn).__name__)
    return name + (
        "(" + ",".join(dependencies(d) for d in node.dependencies) + ")"
        if node.dependencies
        else ""
    )


def policy(path: str) -> str:
    if path in PUBLIC:
        return "public"
    if path == "/api/v2/auth/login":
        return "password"
    if path == "/api/v2/auth/refresh":
        return "refresh JWT"
    if path == "/api/v2/integrations/observations":
        return "append grant"
    if path.startswith("/api/v2/admin/"):
        return "admin JWT"
    return "access JWT"


def inventory() -> str:
    lines = [
        "# HTTP access review",
        "",
        "Every mounted method requires review when its handler or dependency tree changes. The credential column gives the minimum admission policy. Owner, device, epoch, operation and transfer checks inside handlers have separate behavioral tests. CORS preflight, redirects and method errors are middleware behavior.",
        "",
        "| Method | Path | Credential | Handler and declared dependencies |",
        "|---|---|---|---|",
    ]
    seen = set()
    for route in iter_route_contexts(app.routes):
        assert route.endpoint is not None and route.methods and route.path
        handler = (
            route.endpoint.__module__
            + "."
            + (
                dependencies(route.dependant)
                if hasattr(route, "dependant")
                else route.endpoint.__name__
            )
        )
        for method in sorted(route.methods):
            key = (method, route.path)
            assert key not in seen
            seen.add(key)
            lines.append(
                f"| {method} | `{route.path}` | {policy(route.path)} | `{handler}` |"
            )
    return "\n".join(lines) + "\n"


def test_all_mounted_methods_are_reviewed():
    assert inventory() == MANIFEST.read_text()


async def test_retired_account_routes_cannot_mutate_a_logged_in_account(runtime_http):
    client, engine, bearer, _, _ = runtime_http
    before = await database_state(engine)
    for method, suffix in [
        ("POST", "auth/login"),
        ("POST", "auth/refresh"),
        ("GET", "auth/users/me"),
        ("POST", "auth/tokens/observations"),
        ("POST", "auth/tokens/grants"),
        ("DELETE", "auth/tokens/grants/1"),
        ("PUT", "admin/users/1/status"),
    ]:
        response = await client.request(
            method, f"/api/v1/{suffix}", headers=bearer, follow_redirects=False
        )
        assert response.status_code == 404
        assert response.headers["cache-control"] == "private, no-store"
    assert await database_state(engine) == before


def test_openapi_declares_the_credential_of_every_published_operation():
    schema = app.openapi()
    schemes = schema["components"]["securitySchemes"]
    assert not schema.get("security")
    assert set(schemes) == {"BearerAuth", "ObservationToken"}
    assert schemes["BearerAuth"] == {
        "type": "http",
        "scheme": "bearer",
        "bearerFormat": "JWT",
    }
    assert schemes["ObservationToken"]["type"] == "apiKey"
    assert schemes["ObservationToken"]["in"] == "header"
    assert schemes["ObservationToken"]["name"] == "Authorization"
    for path, methods in schema["paths"].items():
        for method, operation in methods.items():
            expected: list[dict[str, list[str]]]
            match policy(path):
                case "public" | "password" | "refresh JWT":
                    expected = []
                case "append grant":
                    expected = [{"ObservationToken": []}]
                case "access JWT" | "admin JWT":
                    expected = [{"BearerAuth": []}]
                case other:
                    raise AssertionError(f"Unreviewed credential {other}")
            assert operation.get("security", []) == expected, (method, path)


async def test_documented_json_login_and_refresh_issue_a_working_bearer(
    runtime_client, runtime_engine
):
    client = runtime_client
    async with async_sessionmaker(runtime_engine).begin() as session:
        session.add(
            User(username="contract-user", password_hash=account_password_hash())
        )
    spec = (await client.get("/openapi.json")).json()
    paths = spec["paths"]
    login_path = "/api/v2/auth/login"
    refresh_path = "/api/v2/auth/refresh"
    me_path = "/api/v2/me"
    for path in [login_path, refresh_path]:
        assert set(paths[path]["post"]["requestBody"]["content"]) == {
            "application/json"
        }
    [security] = paths[me_path]["get"]["security"]
    [scheme_name] = security
    scheme = spec["components"]["securitySchemes"][scheme_name]
    assert scheme["type"] == "http"
    credentials = {"username": "contract-user", "password": TEST_ACCOUNT_PASSWORD}
    assert (await client.post(login_path, data=credentials)).status_code == 422
    login = await client.post(login_path, json=credentials)
    assert login.status_code == 200
    refresh = await client.post(
        refresh_path, json={"refresh_token": login.json()["refresh_token"]}
    )
    assert refresh.status_code == 200
    prefix = scheme["scheme"].capitalize()
    for response in [login, refresh]:
        pair = response.json()
        me = await client.get(
            me_path, headers={"Authorization": f"{prefix} {pair['access_token']}"}
        )
        assert me.status_code == 200
        assert me.json()["public_id"] == login.json()["user_id"]
        wrong_kind = await client.get(
            me_path, headers={"Authorization": f"{prefix} {pair['refresh_token']}"}
        )
        assert wrong_kind.status_code == 401
        assert wrong_kind.headers["WWW-Authenticate"] == "Bearer"


async def test_only_owner_can_see_grant_choices_and_no_account_route_accepts_scoped_credential(
    production_v5,
    tmp_path,
    monkeypatch,
):
    client, engine, headers, _ = production_v5
    target = await setup_grant(production_v5)
    _, restricted = await issue(production_v5, target)
    choices = await client.get("/api/v2/grants/targets", headers=headers)
    assert choices.status_code == 200
    assert [d["device_id"] for d in choices.json()["devices"]] == [target["device_id"]]
    assert [m["metric_uuid"] for m in choices.json()["metrics"]] == [
        target["metric_uuid"]
    ]
    # A different authenticated owner sees neither the metric nor the source.
    credentials = {"username": "grant_other", "password": TEST_ACCOUNT_PASSWORD}
    created = await client.post(
        "/api/v2/admin/users", headers=headers, json={**credentials, "is_admin": False}
    )
    assert created.status_code == 201
    login = await client.post("/api/v2/auth/login", json=credentials)
    assert login.status_code == 200
    other = await client.get(
        "/api/v2/grants/targets",
        headers={"Authorization": "Bearer " + login.json()["access_token"]},
    )
    assert other.status_code == 200 and other.json() == {"devices": [], "metrics": []}
    root = tmp_path / "runtime-material"
    from src.storage.database_adapter import build_database_adapter

    monkeypatch.setattr(
        "src.main.DATABASE_ADAPTER",
        build_database_adapter("sqlite", None, engine.url.database),
    )
    monkeypatch.setattr(
        "src.main.get_settings",
        lambda: SimpleNamespace(
            ASSET_ROOT=root,
            DAYFORGE_EXPECTED_INSTANCE_ID=headers["X-DayForge-Server-Instance"],
            DAYFORGE_EXPECTED_SYNC_EPOCH=headers["X-DayForge-Sync-Epoch"],
        ),
    )
    async with app.router.lifespan_context(app):
        await asyncio.wait_for(app.state.appearance.startup_finished.wait(), 5)
        assert app.state.appearance.runtime.ready
        before = await database_state(engine)
        for route in iter_route_contexts(app.routes):
            assert route.methods and route.path
            if policy(route.path) not in ("admin JWT", "access JWT"):
                continue
            path = re.sub(r"\{[^}]+\}", target["device_id"], route.path)
            for method in route.methods:
                without = [
                    (k, v) for k, v in headers.items() if k.lower() != "authorization"
                ]
                duplicate = list(headers.items()) + list(restricted.items())
                for label, auth in [
                    ("anonymous", without),
                    ("scoped", list((headers | restricted).items())),
                    ("duplicate", duplicate),
                ]:
                    response = await client.request(
                        method,
                        path,
                        headers=auth,
                        json={} if method in ("PUT", "POST", "PATCH") else None,
                    )
                    expected = (
                        422
                        if label == "duplicate"
                        and path.startswith("/api/v2/appearance/")
                        else 401
                    )
                    if expected == 422:
                        assert (
                            response.json()["detail"]["code"] == "ASSET_INPUT_INVALID"
                        )
                    assert response.status_code == expected, (
                        label,
                        method,
                        path,
                        response.status_code,
                    )
        assert await database_state(engine) == before


async def test_device_permission_is_exact_and_unambiguous(production_v5):
    client, engine, headers, device = production_v5
    path = f"/api/v2/devices/{device}/editing"
    before = await database_state(engine)
    for raw in (
        '{"structural_edit_enabled":false,"structural_edit_enabled":true}',
        '{"structural_edit_enabled":1}',
        '{"structural_edit_enabled":"off"}',
    ):
        response = await client.patch(
            path, content=raw, headers=headers | {"Content-Type": "application/json"}
        )
        assert response.status_code == 422
        assert response.headers["cache-control"] == "private, no-store"
        assert await database_state(engine) == before


def test_management_contracts_describe_required_v5_context_and_empty_revoke():
    import json
    from src.v2.replica_context import PROTOCOL_HEADER, INSTANCE_HEADER, EPOCH_HEADER

    live = app.openapi()["paths"]
    v5 = json.loads(
        (
            Path(__file__).resolve().parents[2] / "contracts/next/openapi.json"
        ).read_text()
    )["paths"]
    expected = {PROTOCOL_HEADER, INSTANCE_HEADER, EPOCH_HEADER}
    for method, suffix in [
        ("post", "/make-primary"),
        ("patch", "/editing"),
        ("delete", ""),
    ]:
        path = "/api/v2/devices/{device_id}" + suffix
        metadata = live[path][method]["x-dayforge-protocol-5"]
        assert set(metadata["required_headers"]) == expected
        operation = v5[path][method]
        assert {
            p["name"]
            for p in operation["parameters"]
            if p["in"] == "header" and p["required"]
        } == expected
        assert operation["security"] == [{"BearerAuth": []}]
        if method == "delete":
            assert metadata.get("response_model") is None
            assert "200" not in operation["responses"]
            assert "content" not in operation["responses"]["204"]
