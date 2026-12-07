"""Mounted protocol 5 round fixtures, account isolation and recoverable failures."""

import json
from copy import deepcopy
from pathlib import Path

import pytest
from pydantic import BaseModel, ValidationError
from src.auth.models import User
from tests.round_http_fixtures import journey_batch
from tests.runtime_auth_fixtures import scoped_headers
from tests.account_fixtures import (
    TEST_ACCOUNT_PASSWORD as PASSWORD,
    account_password_hash,
)
from src.v2.challenge_sync_contract import (
    RoundSyncPushRequest,
    RoundSyncPushResponse,
    RoundSyncBootstrapResponse,
    RoundSyncPullResponse,
    RoundTimerCommandBatchRequest,
    RoundTimerCommandBatchResponse,
)
from src.v2.schemas import (
    ServerIdentityResponse,
    SyncBootstrapResponse,
    SyncPullResponse,
    SyncPushRequest,
    SyncPushResponse,
    TimerCommandBatchRequest,
    TimerCommandBatchResponse,
)


FIXTURES = Path(__file__).resolve().parents[2] / "contracts" / "sync-v2"
# Retained only for the offline schema-upgrade oracle in test_validation_upgrade_contract.
VALID_FIXTURES: list[tuple[str, type[BaseModel]]] = [
    ("client/push-all-entities.json", SyncPushRequest),
    ("client/delete-goal.json", SyncPushRequest),
    ("client/conflict-create.json", SyncPushRequest),
    ("client/conflict-remote.json", SyncPushRequest),
    ("client/conflict-stale.json", SyncPushRequest),
    ("client/account-a.json", SyncPushRequest),
    ("client/account-b.json", SyncPushRequest),
    ("client/timer-commands.json", TimerCommandBatchRequest),
    ("server/bootstrap-response.json", SyncBootstrapResponse),
    ("server/push-applied-response.json", SyncPushResponse),
    ("server/pull-with-tombstone-response.json", SyncPullResponse),
    ("server/conflict-response.json", SyncPushResponse),
    ("server/identity-before-response.json", ServerIdentityResponse),
    ("server/identity-after-epoch-reset-response.json", ServerIdentityResponse),
    ("server/timer-commands-response.json", TimerCommandBatchResponse),
]


def fixture(path: str) -> dict:
    with (FIXTURES / path).open(encoding="utf-8") as source:
        return json.load(source)


def with_device(request: dict, device_id: str) -> dict:
    result = deepcopy(request)
    result["device_id"] = device_id
    return result


async def register_account(test_client, async_session, username: str) -> dict[str, str]:
    async_session.add(User(username=username, password_hash=account_password_hash()))
    await async_session.commit()
    response = await test_client.post(
        "/api/v2/auth/login",
        json={"username": username, "password": PASSWORD},
    )
    assert response.status_code == 200, response.text
    return response.json()


async def register_device(test_client, token: str, installation_id: str) -> str:
    response = await test_client.post(
        "/api/v2/devices/register",
        headers=scoped_headers(token),
        json={
            "installation_id": installation_id,
            "protocol_version": 5,
            "challenge_contract": 1,
            "platform": "android",
            "device_class": "interactive",
            "app_version": "2.0",
            "display_name": "Contract fixture device",
        },
    )
    assert response.status_code == 200, response.text
    return response.json()["device_id"]


async def push(test_client, token: str, body: dict):
    return await test_client.post(
        "/api/v2/sync/rounds/push",
        headers=scoped_headers(token),
        json=body,
    )


def typed_roundtrip(model, payload):
    parsed = model.model_validate(payload)
    encoded = parsed.model_dump_json(exclude_none=False)
    recovered = model.model_validate_json(encoded)
    assert (
        recovered == parsed and recovered.model_dump_json(exclude_none=False) == encoded
    )


def test_all_formal_journey_examples_roundtrip_their_frozen_sources():
    samples = json.loads(
        (FIXTURES.parent / "next/first-release-journey.json").read_text()
    )
    assert set(samples) == {
        "push",
        "timer",
        "account-a",
        "account-b",
        "conflict-create",
        "conflict-remote",
        "conflict-stale",
        "delete-goal",
    }
    for name, body in samples.items():
        typed_roundtrip(
            RoundTimerCommandBatchRequest if name == "timer" else RoundSyncPushRequest,
            body,
        )


def test_malformed_first_release_source_is_rejected_by_the_backend_schema():
    body = journey_batch("push", "00000000-0000-4000-8000-000000000001")
    del body["operations"][0]["operation_id"]
    with pytest.raises(ValidationError):
        RoundSyncPushRequest.model_validate(body)


@pytest.mark.asyncio
async def test_live_server_identity_matches_the_versioned_fixture(test_client):
    expected = {
        "protocol_version": 5,
        "capabilities": [
            "sync_v2",
            "timer_commands",
            "timer_takeover",
            "duration_day_allocations",
            "iana_timezones",
            "device_capabilities",
            "household_admin",
            "appearance_default_pack_v1",
        ],
    }
    response = await test_client.get("/api/v2/system/identity")

    assert response.status_code == 200, response.text
    assert response.json()["protocol_version"] == expected["protocol_version"]
    assert response.json()["capabilities"] == expected["capabilities"]


@pytest.mark.asyncio
async def test_lost_response_replay_timezones_and_tombstones_share_one_fixture_matrix(
    test_client,
    async_session,
):
    account = await register_account(test_client, async_session, "contractrecovery")
    token = account["access_token"]
    writer = await register_device(test_client, token, "contract-recovery-writer")
    reader = await register_device(test_client, token, "contract-recovery-reader")
    queued = journey_batch("push", writer)

    first = await push(test_client, token, queued)
    replay_after_lost_response = await push(test_client, token, deepcopy(queued))

    assert first.status_code == 200, first.text
    typed_roundtrip(RoundSyncPushResponse, first.json())
    assert [item["status"] for item in first.json()["results"]] == ["applied"] * 7
    assert [
        item["status"] for item in replay_after_lost_response.json()["results"]
    ] == ["already_applied"] * 7

    pulled = await test_client.get(
        "/api/v2/sync/rounds/changes",
        headers=scoped_headers(token),
        params={"challenge_contract": 1, "device_id": reader, "cursor": 0},
    )
    assert pulled.status_code == 200, pulled.text
    typed_roundtrip(RoundSyncPullResponse, pulled.json())
    changes = pulled.json()["changes"]
    assert len(changes) == 7
    by_uuid = {change["entity_uuid"]: change for change in changes}
    event = by_uuid["40000000-0000-4000-8000-000000000001"]["payload"]
    assert event["local_date"] == "2026-11-01"
    assert event["timezone"] == "America/New_York"
    observation = by_uuid["50000000-0000-4000-8000-000000000001"]["payload"]
    assert observation["occurred_at"] == "2026-01-01T07:30:00Z"
    assert observation["local_date"] == "2025-12-31"
    assert observation["timezone"] == "America/Los_Angeles"

    deletion = journey_batch("delete-goal", writer)
    deleted = await push(test_client, token, deletion)
    assert deleted.status_code == 200, deleted.text
    assert deleted.json()["results"][0]["status"] == "applied"

    after_delete = await test_client.get(
        "/api/v2/sync/rounds/changes",
        headers=scoped_headers(token),
        params={
            "challenge_contract": 1,
            "device_id": reader,
            "cursor": pulled.json()["next_cursor"],
        },
    )
    tombstones = {
        change["entity_uuid"]
        for change in after_delete.json()["changes"]
        if change["operation"] == "delete"
    }
    assert {
        "10000000-0000-4000-8000-000000000001",
        "20000000-0000-4000-8000-000000000001",
        "20000000-0000-4000-8000-000000000002",
    } <= tombstones


@pytest.mark.asyncio
async def test_shared_conflict_fixtures_produce_the_canonical_conflict_shape(
    test_client,
    async_session,
):
    account = await register_account(test_client, async_session, "contractconflict")
    token = account["access_token"]
    device = await register_device(test_client, token, "contract-conflict-device")
    for path in ("conflict-create", "conflict-remote"):
        response = await push(test_client, token, journey_batch(path, device))
        assert response.status_code == 200, response.text
        assert response.json()["results"][0]["status"] == "applied"

    response = await push(
        test_client,
        token,
        journey_batch("conflict-stale", device),
    )
    typed_roundtrip(RoundSyncPushResponse, response.json())
    actual = response.json()["results"][0]
    expected = fixture("server/conflict-response.json")["results"][0]

    assert actual["status"] == expected["status"]
    assert actual["error_code"] == expected["error_code"]
    assert actual["message"] == expected["message"]
    assert actual["conflicting_fields"] == expected["conflicting_fields"]
    assert actual["conflict_kind"] == expected["conflict_kind"]
    assert actual["base_entity"]["title"] == expected["base_entity"]["title"]
    assert actual["local_entity"]["title"] == expected["local_entity"]["title"]
    assert actual["entity"]["title"] == expected["entity"]["title"]


@pytest.mark.asyncio
async def test_same_public_entity_id_is_isolated_by_authenticated_account(
    test_client,
    async_session,
):
    first = await register_account(test_client, async_session, "contractaccounta")
    second = await register_account(test_client, async_session, "contractaccountb")
    first_device = await register_device(
        test_client, first["access_token"], "contract-account-a"
    )
    second_device = await register_device(
        test_client, second["access_token"], "contract-account-b"
    )

    first_push = await push(
        test_client,
        first["access_token"],
        journey_batch("account-a", first_device),
    )
    second_push = await push(
        test_client,
        second["access_token"],
        journey_batch("account-b", second_device),
    )
    assert first_push.json()["results"][0]["status"] == "applied"
    assert second_push.json()["results"][0]["status"] == "applied"

    for account, device, expected in (
        (first, first_device, "First account"),
        (second, second_device, "Second account"),
    ):
        response = await test_client.get(
            "/api/v2/sync/rounds/bootstrap",
            headers=scoped_headers(account["access_token"]),
            params={"challenge_contract": 1, "device_id": device},
        )
        assert response.status_code == 200, response.text
        typed_roundtrip(RoundSyncBootstrapResponse, response.json())
        assert [item["payload"]["title"] for item in response.json()["changes"]] == [
            expected
        ]

    stolen = await test_client.get(
        "/api/v2/sync/rounds/bootstrap",
        headers=scoped_headers(second["access_token"]),
        params={"challenge_contract": 1, "device_id": first_device},
    )
    assert stolen.status_code == 404
    assert stolen.json()["detail"]["code"] == "DEVICE_NOT_FOUND"


@pytest.mark.asyncio
async def test_ordered_cross_midnight_timer_fixture_is_idempotent(
    test_client,
    async_session,
):
    account = await register_account(test_client, async_session, "contracttimer")
    token = account["access_token"]
    device = await register_device(test_client, token, "contract-timer-device")
    setup = journey_batch("push", device)
    created = await push(test_client, token, setup)
    assert [item["status"] for item in created.json()["results"]] == ["applied"] * 7

    commands = journey_batch("timer", device)
    first = await test_client.post(
        "/api/v2/timers/rounds/commands",
        headers=scoped_headers(token),
        json=commands,
    )
    replay = await test_client.post(
        "/api/v2/timers/rounds/commands",
        headers=scoped_headers(token),
        json=deepcopy(commands),
    )

    assert first.status_code == 200, first.text
    typed_roundtrip(RoundTimerCommandBatchResponse, first.json())
    assert [item["status"] for item in first.json()["results"]] == ["applied"] * 4
    assert first.json()["results"][-1]["session"]["state"] == "completed"
    assert first.json()["results"][-1]["session"]["active_elapsed_ms"] == 60_000
    assert [item["status"] for item in replay.json()["results"]] == [
        "already_applied"
    ] * 4

    pulled = await test_client.get(
        "/api/v2/sync/rounds/changes",
        headers=scoped_headers(token),
        params={"challenge_contract": 1, "device_id": device, "cursor": 0},
    )
    timer_event = next(
        item
        for item in pulled.json()["changes"]
        if item["entity_uuid"] == "80000000-0000-4000-8000-000000000001"
    )
    assert timer_event["payload"]["day_allocations"] == [
        {
            "local_date": "2026-08-03",
            "timezone": "Asia/Shanghai",
            "duration_milliseconds": 30_000,
        },
        {
            "local_date": "2026-08-04",
            "timezone": "Asia/Shanghai",
            "duration_milliseconds": 30_000,
        },
    ]


@pytest.mark.asyncio
async def test_malformed_fixture_returns_422_without_creating_a_change(
    test_client,
    async_session,
):
    account = await register_account(test_client, async_session, "contractmalformed")
    token = account["access_token"]
    device = await register_device(test_client, token, "contract-malformed-device")
    malformed = journey_batch("push", device)
    del malformed["operations"][0]["operation_id"]

    response = await push(test_client, token, malformed)
    assert response.status_code == 422

    snapshot = await test_client.get(
        "/api/v2/sync/rounds/bootstrap",
        headers=scoped_headers(token),
        params={"challenge_contract": 1, "device_id": device},
    )
    assert snapshot.status_code == 200, snapshot.text
    assert snapshot.json()["changes"] == []
