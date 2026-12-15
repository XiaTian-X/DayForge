"""First-release round routes: real auth, migrations and production HTTP commit boundary."""

from httpx import ASGITransport, AsyncClient
import pytest
from sqlalchemy import text

from src.main import app
from src.v2 import read_service, service
from tests.round_http_fixtures import initial_push
from tests.runtime_auth_fixtures import scoped_headers
from tests.account_fixtures import TEST_ACCOUNT_PASSWORD
from tests.test_asset_declarations import setup
from tests.test_http_commit_boundary import database_state
from tests.test_next_structural_sync import METRIC, metric, node, operation, request
from tests.test_one_time_mutations import operation as fact_operation


@pytest.fixture
async def structural_http(runtime_engine):
    factory, contexts = await setup(runtime_engine)
    async with AsyncClient(
        transport=ASGITransport(app=app, raise_app_exceptions=False),
        base_url="http://test",
    ) as client:
        login = await client.post(
            "/api/v2/auth/login",
            json={"username": "asset-user-1", "password": TEST_ACCOUNT_PASSWORD},
        )
        assert login.status_code == 200
        headers = scoped_headers(login.json()["access_token"])
        registered = await client.post(
            "/api/v2/devices/register",
            headers=headers,
            json={
                "installation_id": "asset-device-1",
                "platform": "android",
                "device_class": "interactive",
                "protocol_version": 5,
                "challenge_contract": 1,
            },
        )
        assert (
            registered.status_code == 200
            and registered.json()["device_id"] == contexts[1].device_id
        )
        yield client, contexts[1], headers


@pytest.mark.parametrize(
    "failure", ["commit", "response", "operation-result", "cursor"]
)
async def test_full_http_failure_rolls_back_structure_appearance_fact_and_auth_then_replays(
    runtime_engine, structural_http, failure, monkeypatch
):
    client, context, headers = structural_http
    if failure == "response":
        # Return a damaged serialized result to FastAPI after the real writes;
        # native response validation must roll back the request transaction.
        from src.v2.challenge_sync_contract import RoundSyncPushResponse

        monkeypatch.setattr(
            RoundSyncPushResponse,
            "model_validate",
            lambda value: value | {"unknown_response_field": True},
        )
    else:
        async with runtime_engine.begin() as connection:
            if failure == "commit":
                await connection.execute(
                    text(
                        "CREATE TABLE commit_fault (bad_user INTEGER REFERENCES users(id) DEFERRABLE INITIALLY DEFERRED)"
                    )
                )
                trigger = "AFTER INSERT ON metric_appearances BEGIN INSERT INTO commit_fault VALUES (-999999); END"
            else:
                target = (
                    "UPDATE ON sync_operations"
                    if failure == "operation-result"
                    else "INSERT ON sync_cursors"
                )
                trigger = f"BEFORE {target} BEGIN SELECT RAISE(ABORT, 'injected outer failure'); END"
            await connection.execute(text(f"CREATE TRIGGER injected {trigger}"))
    before = await database_state(runtime_engine)
    body = request(
        context,
        [
            operation(node(once=True)),
            fact_operation(),
            operation(metric(), identity=METRIC, kind="metric"),
        ],
    ).model_dump(mode="json")
    failed = await client.post(
        "/api/v2/sync/rounds/push", headers=headers, json=initial_push(body)
    )
    assert failed.status_code == 500
    assert "applied" not in failed.text and "FOREIGN KEY" not in failed.text
    assert await database_state(runtime_engine) == before
    if failure == "response":
        monkeypatch.undo()
    if failure != "response":
        async with runtime_engine.begin() as connection:
            await connection.execute(text("DROP TRIGGER injected"))
    applied = await client.post(
        "/api/v2/sync/rounds/push", headers=headers, json=initial_push(body)
    )
    assert applied.status_code == 200, applied.text
    assert [item["status"] for item in applied.json()["results"]] == ["applied"] * 3
    replay = await client.post(
        "/api/v2/sync/rounds/push", headers=headers, json=initial_push(body)
    )
    assert replay.status_code == 200
    assert replay.json()["results"] == [
        {**item, "status": "already_applied"} for item in applied.json()["results"]
    ]
    recovered = await client.get(
        "/api/v2/sync/rounds/bootstrap",
        headers=headers,
        params={"challenge_contract": 1, "device_id": context.device_id},
    )
    assert recovered.status_code == 200, recovered.text
    data = recovered.json()
    assert len(data["changes"]) == 3 and data["next_cursor"] == 3
    assert data["one_time_checkpoints"][0]["state"]["version"] == 1
    for change in data["changes"]:
        if change["entity_type"] in {"plan_node", "metric"}:
            assert "appearance" in change["payload"] and "icon" not in change["payload"]


async def test_http_recovery_rejects_incomplete_history_and_preserves_entire_database(
    runtime_engine, structural_http
):
    client, context, headers = structural_http
    body = request(context, [operation(node(once=True)), fact_operation()]).model_dump(
        mode="json"
    )
    assert (
        await client.post(
            "/api/v2/sync/rounds/push", headers=headers, json=initial_push(body)
        )
    ).status_code == 200
    async with runtime_engine.begin() as connection:
        await connection.execute(text("DELETE FROM activity_events"))
    before = await database_state(runtime_engine)
    failed = await client.get(
        "/api/v2/sync/rounds/bootstrap",
        headers=headers,
        params={"challenge_contract": 1, "device_id": context.device_id},
    )
    assert failed.status_code == 400
    assert failed.json()["detail"]["code"] == "TASK_HISTORY_INCOMPLETE"
    assert await database_state(runtime_engine) == before


@pytest.mark.parametrize("kind", ["push", "bootstrap"])
async def test_real_snapshot_race_retries_original_identity_without_partial_appearance(
    runtime_engine, structural_http, monkeypatch, kind
):
    client, context, headers = structural_http
    initial = request(context, [operation(node(once=True))]).model_dump(mode="json")
    assert (
        await client.post(
            "/api/v2/sync/rounds/push", headers=headers, json=initial_push(initial)
        )
    ).status_code == 200
    module = service if kind == "push" else read_service
    original_require = module.require_device
    winner_state = None
    triggered = False

    async def concurrent_fact(user_id, public_id, session):
        nonlocal winner_state, triggered
        device = await original_require(user_id, public_id, session)
        if not triggered:
            triggered = True
            winner = await client.post(
                "/api/v2/sync/rounds/push",
                headers=headers,
                json=initial_push(
                    request(context, [fact_operation()]).model_dump(mode="json")
                ),
            )
            assert (
                winner.status_code == 200
                and winner.json()["results"][0]["status"] == "applied"
            )
            winner_state = await database_state(runtime_engine)
        return device

    monkeypatch.setattr(module, "require_device", concurrent_fact)
    body = request(
        context, [operation(node(once=True, title="after race"), revision=1)]
    ).model_dump(mode="json")

    async def send():
        if kind == "push":
            return await client.post(
                "/api/v2/sync/rounds/push", headers=headers, json=initial_push(body)
            )
        return await client.get(
            "/api/v2/sync/rounds/bootstrap",
            headers=headers,
            params={"challenge_contract": 1, "device_id": context.device_id},
        )

    failed = await send()
    assert failed.status_code == 503, failed.text
    assert failed.json()["detail"]["code"] == "DATABASE_BUSY"
    assert failed.headers["Retry-After"] == "1"
    assert (
        winner_state is not None
        and await database_state(runtime_engine) == winner_state
    )
    retried = await send()
    assert retried.status_code == 200, retried.text
    if kind == "push":
        result = retried.json()["results"][0]
        assert result["status"] == "applied" and result["revision"] == 2
        replay = await send()
        assert replay.json()["results"] == [{**result, "status": "already_applied"}]
    recovered = await client.get(
        "/api/v2/sync/rounds/bootstrap",
        headers=headers,
        params={"challenge_contract": 1, "device_id": context.device_id},
    )
    assert recovered.status_code == 200, recovered.text
    assert recovered.json()["one_time_checkpoints"][0]["state"]["version"] == 1
