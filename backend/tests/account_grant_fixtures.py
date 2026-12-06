"""Real HTTP issuance, hardware registration and append for synthetic account tests."""

from uuid import uuid4

from src.v2.replica_context import EPOCH_HEADER, INSTANCE_HEADER, PROTOCOL_HEADER
from tests.test_next_structural_sync import metric, operation


async def create_target(client, admin, owner, public):
    identity_response = await client.get("/api/v2/system/identity")
    assert identity_response.status_code == 200
    identity = identity_response.json()
    assert identity["protocol_version"] == 5
    owner = owner | {
        PROTOCOL_HEADER: "5",
        INSTANCE_HEADER: identity["server_instance_id"],
        EPOCH_HEADER: identity["sync_epoch"],
    }
    interactive = await client.post(
        "/api/v2/devices/register",
        headers=owner,
        json=dict(
            installation_id="interactive-" + public,
            platform="android",
            protocol_version=5,
            challenge_contract=1,
        ),
    )
    assert interactive.status_code == 200
    target = str(uuid4())
    create = operation(metric(), identity=target, kind="metric")
    response = await client.post(
        "/api/v2/sync/rounds/push",
        headers=owner,
        json=dict(
            device_id=interactive.json()["device_id"],
            operations=[create],
            challenge_contract=1,
            contexts=[dict(source_uuid=create["operation_id"], head=None)],
        ),
    )
    assert response.status_code == 200
    assert response.json()["results"][0]["status"] == "applied"
    return await provision_source(client, admin, owner, public, target)


async def provision_source(client, admin, owner, public, metric_uuid):
    """Issue through the real administrator provisioning and owner registration paths."""
    source = dict(
        installation_id=f"account-scale-{public}",
        platform="hardware",
        device_class="hardware",
    )
    prepared = await client.post(
        f"/api/v2/admin/users/{public}/devices", headers=admin, json=source
    )
    assert prepared.status_code == 201
    device = await client.post(
        "/api/v2/devices/register",
        headers=owner,
        json=dict(source, protocol_version=5, challenge_contract=1),
    )
    assert device.status_code == 200
    assert device.json()["device_id"] == prepared.json()["device_id"]
    return dict(
        name="account-probe",
        expires_in_days=1,
        device_id=device.json()["device_id"],
        metric_uuid=metric_uuid,
        source_type="smart_device",
    )


async def issue_grant(client, owner, grant):
    response = await client.post("/api/v2/grants", headers=owner, json=grant)
    assert response.status_code == 201
    return {"Authorization": "Token " + response.json()["token"]}


async def submit_reading(client, machine, event):
    return await client.post(
        "/api/v2/integrations/observations",
        headers=machine,
        json=dict(
            external_event_id=event,
            value="60.75",
            unit="kg",
            occurred_at="2026-01-01T07:35:00Z",
            timezone="America/Los_Angeles",
            local_date="2025-12-31",
        ),
    )
