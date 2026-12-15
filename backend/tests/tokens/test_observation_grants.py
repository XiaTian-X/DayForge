"""Restricted credentials through migrated SQLite, real HTTP and real COMMIT."""

from datetime import datetime, timezone
import json
from uuid import uuid4

import pytest
from sqlalchemy import text

from tests.test_http_commit_boundary import database_state, runtime_http as runtime_http
from tests.test_next_structural_sync import metric, operation
from tests.test_v5_production_sync import production_v5 as production_v5

GRANTS = "/api/v2/grants"
APPEND = "/api/v2/integrations/observations"
BODY = dict(
    external_event_id="reading-1",
    value="70.125",
    unit="kg",
    occurred_at="2026-12-01T08:00:00+08:00",
    timezone="Asia/Shanghai",
    local_date="2026-12-01",
)


async def setup_grant(runtime, *, automation=False):
    client, engine, headers, primary = runtime
    async with engine.connect() as db:
        owner = (
            await db.execute(
                text("SELECT public_id FROM users WHERE username='commit-owner'")
            )
        ).scalar_one()
    device = dict(
        installation_id=str(uuid4()),
        platform="service" if automation else "hardware",
        device_class="automation" if automation else "hardware",
    )
    provision = await client.post(
        f"/api/v2/admin/users/{owner}/devices", headers=headers, json=device
    )
    assert provision.status_code == 201, provision.text
    register = await client.post(
        "/api/v2/devices/register",
        headers=headers,
        json=dict(device, protocol_version=5, challenge_contract=1),
    )
    assert register.status_code == 200, register.text
    mid = str(uuid4())
    create = operation(dict(metric(), name=mid), identity=mid, kind="metric")
    sync = await client.post(
        "/api/v2/sync/rounds/push",
        headers=headers,
        json=dict(
            device_id=primary,
            operations=[create],
            challenge_contract=1,
            contexts=[dict(source_uuid=create["operation_id"], head=None)],
        ),
    )
    assert (
        sync.status_code == 200 and sync.json()["results"][0]["status"] == "applied"
    ), sync.text
    return dict(
        device_id=register.json()["device_id"],
        metric_uuid=mid,
        source_type="automation" if automation else "smart_device",
        expires_in_days=90,
        name="scale",
    )


async def issue(runtime, target):
    client, _, headers, _ = runtime
    result = await client.post(GRANTS, headers=headers, json=target)
    assert result.status_code == 201, result.text
    assert "no-store" in result.headers["cache-control"]
    row = result.json()
    assert row["active"] and row["scope"] == "metric_observation.append"
    assert all(row[k] == target[k] for k in ("device_id", "metric_uuid", "source_type"))
    return row["id"], {"Authorization": "Token " + row["token"]}


@pytest.mark.parametrize("automation", [False, True])
async def test_append_replay_rotation_and_no_delegation(production_v5, automation):
    client, engine, owner, primary = production_v5
    target = await setup_grant(production_v5, automation=automation)
    key, header = await issue(production_v5, target)
    before = await database_state(engine)
    for method, path, body in [
        ("GET", GRANTS, None),
        ("POST", GRANTS, target),
        ("DELETE", f"{GRANTS}/{key}", None),
        ("GET", "/api/v2/devices", None),
        ("POST", f"/api/v2/devices/{primary}/make-primary", None),
        (
            "POST",
            "/api/v2/sync/rounds/push",
            dict(device_id=primary, operations=[], challenge_contract=1, contexts=[]),
        ),
        ("GET", "/api/v2/sync/rounds/recovery-preview", None),
        ("GET", "/api/v2/admin/users", None),
    ]:
        response = await client.request(method, path, json=body, headers=owner | header)
        assert response.status_code == 401, (method, path, response.text)
    assert await database_state(engine) == before

    first = await client.post(APPEND, headers=header, json=BODY)
    assert first.status_code == 200, first.text
    data = first.json()
    assert data["status"] == "applied" and set(data) == {
        "status",
        "operation_id",
        "entity_uuid",
    }
    assert (await client.post(APPEND, headers=header, json=BODY)).json() == dict(
        data, status="already_applied"
    )
    before = await database_state(engine)
    conflict = await client.post(APPEND, headers=header, json=dict(BODY, value="71"))
    assert conflict.status_code == 409 and conflict.json() == {
        "detail": {"code": "OPERATION_ID_REUSED"}
    }
    assert await database_state(engine) == before
    listed = (await client.get(GRANTS, headers=owner)).json()
    entry = next(item for item in listed if item["id"] == key)
    assert entry["active"] and entry["last_used_at"] and "token" not in entry
    assert (
        await client.delete(
            f"{GRANTS}/{key}",
            headers=owner | {"X-DayForge-Grant-ID": entry["revocation_id"]},
        )
    ).status_code == 204
    assert (await client.post(APPEND, headers=header, json=BODY)).status_code == 401
    _, replacement = await issue(production_v5, target)
    assert (await client.post(APPEND, headers=replacement, json=BODY)).json() == dict(
        data, status="already_applied"
    )
    views = []
    for method in ("changes", "bootstrap"):
        result = await client.get(
            "/api/v2/sync/rounds/" + method,
            headers=owner,
            params=dict(device_id=primary, challenge_contract=1),
        )
        assert result.status_code == 200, result.text
        items = [
            i
            for i in result.json()["changes"]
            if i["entity_uuid"] == data["entity_uuid"]
        ]
        assert len(items) == 1 and items[0]["revision"] == 1
        views.append(items[0]["payload"])
    assert views[0] == views[1]
    assert (
        views[0]["source_device_id"] == target["device_id"]
        and views[0]["source_type"] == target["source_type"]
    )
    assert (
        views[0]["external_event_id"] == BODY["external_event_id"]
        and views[0]["metric_uuid"] == target["metric_uuid"]
    )
    assert str(views[0]["value"]) == "70.125"


async def test_denied_requests_leave_no_effect_or_usage_stamp(production_v5):
    client, engine, owner, primary = production_v5
    target = await setup_grant(production_v5)
    _, header = await issue(production_v5, target)
    before = await database_state(engine)
    for patch in (
        dict(device_id=primary),
        dict(source_type="automation"),
        dict(metric_uuid=str(uuid4())),
    ):
        assert (
            await client.post(GRANTS, headers=owner, json=target | patch)
        ).status_code == 403
    for patch in (
        dict(scope="*"),
        dict(expires_in_days=91),
        dict(expires_in_days=True),
        dict(expires_in_days=None),
    ):
        assert (
            await client.post(GRANTS, headers=owner, json=target | patch)
        ).status_code == 422
    for patch in (
        dict(metric_uuid=target["metric_uuid"]),
        dict(device_id=primary),
        dict(action="delete"),
        dict(owner_id=1),
        dict(source_type="app"),
        dict(external_event_id="  "),
        dict(external_event_id=None),
        dict(value="70.1234567"),
        dict(value="NaN"),
        dict(unit="lb"),
        dict(local_date="2026-12-02"),
    ):
        result = await client.post(APPEND, headers=header, json=BODY | patch)
        assert result.status_code == 422, (patch, result.text)
    repeated = json.dumps(BODY)[:-1] + ',"value":"2"}'
    assert (
        await client.post(
            APPEND,
            headers=header | {"Content-Type": "application/json"},
            content=repeated,
        )
    ).status_code == 422
    for bad in [
        owner,
        {},
        list(header.items()) * 2,
        {"Authorization": "Bearer " + header["Authorization"][6:]},
    ]:
        assert (await client.post(APPEND, headers=bad, json=BODY)).status_code == 401
    assert await database_state(engine) == before


@pytest.mark.parametrize(
    "change",
    [
        "UPDATE users SET auth_version=auth_version+1",
        "UPDATE users SET status='disabled',is_active=0",
        "UPDATE server_instances SET protocol_version=4",
        "UPDATE server_instances SET sync_epoch='00000000-0000-4000-8000-000000000001'",
        "UPDATE server_instances SET instance_uuid='00000000-0000-4000-8000-000000000001'",
        "UPDATE client_devices SET registered_protocol_version=4",
        "UPDATE client_devices SET capability_revision=capability_revision+1",
        "UPDATE client_devices SET revoked_at=CURRENT_TIMESTAMP",
        "UPDATE tracked_metrics SET deleted_at=CURRENT_TIMESTAMP",
        "UPDATE api_tokens SET expires_at=NULL",
        "UPDATE api_tokens SET token_hash=substr(token_hash,1,length(token_hash)-1)||'!'",
    ],
)
async def test_recheck_even_for_exact_replay(production_v5, change):
    client, engine, _, _ = production_v5
    target = await setup_grant(production_v5)
    _, header = await issue(production_v5, target)
    assert (await client.post(APPEND, headers=header, json=BODY)).status_code == 200
    async with engine.begin() as db:
        await db.execute(text(change))
    before = await database_state(engine)
    assert (await client.post(APPEND, headers=header, json=BODY)).status_code == 401
    assert await database_state(engine) == before


async def test_real_commit_failure_rolls_back_fact_receipt_cursor_and_last_use(
    production_v5,
):
    client, engine, _, _ = production_v5
    target = await setup_grant(production_v5)
    _, header = await issue(production_v5, target)
    async with engine.begin() as db:
        await db.execute(
            text(
                "CREATE TABLE grant_fault (bad_user INTEGER REFERENCES users(id) DEFERRABLE INITIALLY DEFERRED)"
            )
        )
        await db.execute(
            text(
                "CREATE TRIGGER fail_grant AFTER UPDATE OF last_used_at ON api_tokens BEGIN INSERT INTO grant_fault VALUES (-99999); END"
            )
        )
    before = await database_state(engine)
    failed = await client.post(APPEND, headers=header, json=BODY)
    assert failed.status_code == 500
    assert await database_state(engine) == before
    async with engine.begin() as db:
        await db.execute(text("DROP TRIGGER fail_grant"))
    retry = await client.post(APPEND, headers=header, json=BODY)
    assert retry.status_code == 200 and retry.json()["status"] == "applied"


async def test_expiry_crossed_before_commit_rolls_back(production_v5, monkeypatch):
    from src.tokens import observations

    client, engine, _, _ = production_v5
    target = await setup_grant(production_v5)
    _, header = await issue(production_v5, target)
    original = observations.process_push

    async def expire_after_flush(*args, **kwargs):
        result = await original(*args, **kwargs)
        monkeypatch.setattr(
            "src.tokens.grants.utc_now",
            lambda: datetime(2099, 1, 1, tzinfo=timezone.utc),
        )
        return result

    monkeypatch.setattr(observations, "process_push", expire_after_flush)
    before = await database_state(engine)
    assert (await client.post(APPEND, headers=header, json=BODY)).status_code == 401
    assert await database_state(engine) == before


async def test_corrupt_replay_never_reports_success_or_exposes_other_fields(
    production_v5,
):
    client, engine, _, _ = production_v5
    target = await setup_grant(production_v5)
    _, header = await issue(production_v5, target)
    reply = await client.post(APPEND, headers=header, json=BODY)
    assert reply.status_code == 200
    async with engine.begin() as db:
        params = {"op": reply.json()["operation_id"]}
        record = json.loads(
            (
                await db.execute(
                    text(
                        "SELECT result_json FROM sync_operations WHERE operation_id=:op"
                    ),
                    params,
                )
            ).scalar_one()
        )
        record["entity"]["value"] = 88
        record["entity"]["note"] = "private text"
        await db.execute(
            text(
                "UPDATE sync_operations SET result_json=:result WHERE operation_id=:op"
            ),
            params | {"result": json.dumps(record)},
        )
    before = await database_state(engine)
    rejected = await client.post(APPEND, headers=header, json=BODY)
    assert rejected.status_code == 409 and rejected.json() == {
        "detail": {"code": "INVALID_OBSERVATION_RECEIPT"}
    }
    assert await database_state(engine) == before


async def test_edit_unit_preserves_old_receipt_but_new_append_requires_current_unit(
    production_v5,
):
    client, engine, _, _ = production_v5
    target = await setup_grant(production_v5)
    _, header = await issue(production_v5, target)
    reply = await client.post(APPEND, headers=header, json=BODY)
    assert reply.status_code == 200
    async with engine.begin() as db:
        await db.execute(text("UPDATE tracked_metrics SET unit='lb'"))
    replay = await client.post(APPEND, headers=header, json=BODY)
    assert replay.json() == dict(reply.json(), status="already_applied")
    new = dict(BODY, external_event_id="reading-2")
    before = await database_state(engine)
    assert (await client.post(APPEND, headers=header, json=new)).status_code == 422
    assert await database_state(engine) == before
    assert (
        await client.post(APPEND, headers=header, json=dict(new, unit="lb"))
    ).status_code == 200


async def test_real_grant_rejected_at_all_appearance_methods(
    production_v5, tmp_path, monkeypatch
):
    import asyncio
    from tests.test_asset_production_http import configure_component_storage
    from src.main import app

    # Isolate lifespan startup from host bootstrap credentials, asset paths
    # and the settings cache cleared by unrelated configuration tests.
    assets = tmp_path / "grant-assets"
    assets.mkdir()
    configure_component_storage(monkeypatch, assets)

    client, engine, owner, _ = production_v5
    target = await setup_grant(production_v5)
    _, header = await issue(production_v5, target)
    root = "/api/v2/appearance/"
    paths = {
        "assets/" + str(uuid4()),
        "packs/" + str(uuid4()) + "/versions/1",
        "assets/" + str(uuid4()) + "/content/light",
        "default-pack",
    }
    before = await database_state(engine)
    async with app.router.lifespan_context(app):
        await asyncio.wait_for(app.state.appearance.startup_finished.wait(), 5)
        assert app.state.appearance.runtime.ready
        for method, targets in [("PUT", paths), ("GET", paths | {"quota", "catalog"})]:
            for path in targets:
                reply = await client.request(
                    method, root + path, headers=owner | header
                )
                assert reply.status_code == 401, (method, path, reply.text)
    assert await database_state(engine) == before


async def test_last_write_can_invalidate_authority_before_commit(production_v5):
    client, engine, _, _ = production_v5
    target = await setup_grant(production_v5)
    _, header = await issue(production_v5, target)
    async with engine.begin() as db:
        await db.execute(
            text(
                "CREATE TRIGGER expire_source AFTER UPDATE OF last_used_at ON api_tokens BEGIN UPDATE client_devices SET revoked_at=CURRENT_TIMESTAMP; END"
            )
        )
    before = await database_state(engine)
    assert (await client.post(APPEND, headers=header, json=BODY)).status_code == 401
    assert await database_state(engine) == before


@pytest.mark.parametrize("admin", [False, True])
async def test_mixed_version_and_stale_revocation_fail_closed(production_v5, admin):
    client, engine, owner, _ = production_v5
    target = await setup_grant(production_v5)
    async with engine.connect() as db:
        uid = (
            await db.execute(
                text("SELECT public_id FROM users WHERE username='commit-owner'")
            )
        ).scalar_one()
    listing = f"/api/v2/admin/users/{uid}/grants" if admin else GRANTS
    legacy = f"/api/v1/admin/users/{uid}/tokens" if admin else "/api/v1/auth/tokens"
    assert (await client.post(legacy, headers=owner, json=target)).status_code == 404
    if admin:
        assert (
            await client.post(listing, headers=owner, json=target)
        ).status_code == 405
    first = (await client.post(GRANTS, headers=owner, json=target)).json()
    old = owner | {"X-DayForge-Grant-ID": first["revocation_id"]}
    path = f"{listing}/{first['id']}"
    assert (
        await client.delete(f"{legacy}/{first['id']}", headers=old)
    ).status_code == 404
    assert (
        await client.delete(f"{legacy}/grants/{first['id']}", headers=old)
    ).status_code == 404
    assert (await client.delete(path, headers=old)).status_code == 204
    second = (await client.post(GRANTS, headers=owner, json=target)).json()
    assert (
        first["id"] == second["id"]
        and first["revocation_id"] != second["revocation_id"]
    )
    current = owner | {"X-DayForge-Grant-ID": second["revocation_id"]}
    before = await database_state(engine)
    assert (await client.delete(path, headers=old)).status_code == 404
    assert (await client.delete(path, headers=owner)).status_code == 422
    duplicate = list(current.items()) + [
        ("X-DayForge-Grant-ID", second["revocation_id"])
    ]
    assert (await client.delete(path, headers=duplicate)).status_code == 422
    assert await database_state(engine) == before
    assert (await client.delete(path, headers=current)).status_code == 204
