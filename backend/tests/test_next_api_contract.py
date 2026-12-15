"""Shared protocol 5 vectors and the OpenAPI contract for the first-release routes."""

from copy import deepcopy
import json
from pathlib import Path
import re

import pytest
from pydantic import BaseModel

from src.v2.asset_api_contract import (
    AssetDeclaration,
    AssetRecord,
    AssetTransferReceipt,
    PackDeclaration,
    AppearanceCatalogPage,
    AppearanceQuota,
    AssetSyncContext,
    validate_asset_record_binding,
    validate_transfer_binding,
    validate_catalog_binding,
    validate_pack_binding,
)
from src.v2.next_sync_contract import (
    NextPlanNodePayload,
    NextMetricPayload,
    NextSyncPushRequest,
    NextSyncBootstrapResponse,
    NextSyncOperationResult,
    NextSyncPullResponse,
    validate_task_result_binding,
    validate_next_sync_operation,
)
from src.v2.schemas import PlanNodePayload, MetricPayload, SyncBootstrapResponse

FIXTURE = json.loads(
    (Path(__file__).resolve().parents[2] / "contracts/next/api.json").read_text()
)
MODELS: dict[str, type[BaseModel]] = {
    "task": NextPlanNodePayload,
    "metric": NextMetricPayload,
    "push": NextSyncPushRequest,
    "bootstrap": NextSyncBootstrapResponse,
    "conflict": NextSyncOperationResult,
    "accepted": NextSyncOperationResult,
    "asset_declaration": AssetDeclaration,
    "asset_record": AssetRecord,
    "receipt": AssetTransferReceipt,
    "pack_declaration": PackDeclaration,
    "catalog": AppearanceCatalogPage,
    "quota": AppearanceQuota,
}


def mutate(source, case):
    raw = deepcopy(source)
    if not case["path"]:
        return raw
    cursor = raw
    for key in case["path"][:-1]:
        cursor = cursor[key]
    if case.get("operation") == "remove":
        del cursor[case["path"][-1]]
    else:
        cursor[case["path"][-1]] = deepcopy(case["value"])
    return raw


@pytest.mark.parametrize("name", list(MODELS))
def test_valid_next_api_vectors_round_trip(name):
    model = MODELS[name]
    parsed = model.model_validate(FIXTURE[name])
    assert model.model_validate_json(parsed.model_dump_json()) == parsed
    if isinstance(parsed, NextSyncPushRequest):
        for operation in parsed.operations:
            validate_next_sync_operation(operation)


@pytest.mark.parametrize("case", FIXTURE["invalid"], ids=lambda case: case["name"])
def test_invalid_next_api_vectors(case):
    with pytest.raises(ValueError):
        parsed = MODELS[case["model"]].model_validate(
            mutate(FIXTURE[case["model"]], case)
        )
        if isinstance(parsed, NextSyncPushRequest):
            for operation in parsed.operations:
                validate_next_sync_operation(operation)


def test_bad_domain_payload_does_not_reject_the_whole_envelope():
    raw = deepcopy(FIXTURE["push"])
    invalid = deepcopy(raw["operations"][0])
    invalid["operation_id"] = FIXTURE["context"]["device_id"]
    invalid["payload"]["one_time_state_after"] = None
    raw["operations"].append(invalid)
    envelope = NextSyncPushRequest.model_validate(raw)
    assert len(envelope.operations) == 2
    validate_next_sync_operation(envelope.operations[0])
    with pytest.raises(ValueError):
        validate_next_sync_operation(envelope.operations[1])


@pytest.mark.parametrize("case", FIXTURE["bindings"], ids=lambda case: case["name"])
def test_response_binding_rejects_old_scope_and_wrong_identity(case):
    def validate():
        request = AssetDeclaration.model_validate(FIXTURE["asset_declaration"])
        if case["type"] == "asset":
            validate_asset_record_binding(
                request,
                AssetRecord.model_validate(mutate(FIXTURE["asset_record"], case)),
            )
        elif case["type"] == "transfer":
            validate_transfer_binding(
                request,
                "light",
                AssetTransferReceipt.model_validate(mutate(FIXTURE["receipt"], case)),
            )
        elif case["type"] == "pack":
            validate_pack_binding(
                PackDeclaration.model_validate(FIXTURE["pack_declaration"]),
                PackDeclaration.model_validate(
                    mutate(FIXTURE["pack_declaration"], case)
                ),
            )
        elif case["type"] in {"task", "accepted_task"}:
            operation = NextSyncPushRequest.model_validate(FIXTURE["push"]).operations[
                0
            ]
            validate_task_result_binding(
                operation,
                NextSyncOperationResult.model_validate(
                    mutate(
                        FIXTURE[
                            "accepted"
                            if case["type"] == "accepted_task"
                            else "conflict"
                        ],
                        case,
                    )
                ),
            )
        else:
            validate_catalog_binding(
                request.context,
                0,
                None,
                AppearanceCatalogPage.model_validate(mutate(FIXTURE["catalog"], case)),
            )

    if case["valid"]:
        validate()
    else:
        with pytest.raises(ValueError):
            validate()


def test_catalog_watermark_cursor_long_range_and_lowered_quota():
    raw = deepcopy(FIXTURE["catalog"])
    raw.update(entries=raw["entries"][:1], next_cursor=1, has_more=True)
    page = AppearanceCatalogPage.model_validate(raw)
    context = AssetSyncContext.model_validate(FIXTURE["context"])
    validate_catalog_binding(context, 0, 3, page)
    for after, through in ((1, 3), (0, 4), (-1, 3), (4, 3)):
        with pytest.raises(ValueError):
            validate_catalog_binding(context, after, through, page)
    raw.update(
        entries=[],
        next_cursor=9_223_372_036_854_775_807,
        through_sequence=9_223_372_036_854_775_807,
        has_more=False,
    )
    assert (
        AppearanceCatalogPage.model_validate(raw).next_cursor
        == 9_223_372_036_854_775_807
    )
    assert (
        AppearanceQuota.model_validate(
            {**FIXTURE["quota"], "byte_limit": 1}
        ).reserved_bytes
        == 640
    )


def test_same_blob_variant_availability_and_missing_dark_transfer():
    raw = deepcopy(FIXTURE["asset_record"])
    raw["asset"]["dark"] = raw["asset"]["light"]
    for variants in ([], ["light", "dark"]):
        AssetRecord.model_validate({**raw, "ready_variants": variants})
    with pytest.raises(ValueError):
        AssetRecord.model_validate({**raw, "ready_variants": ["light"]})
    request = AssetDeclaration.model_validate(FIXTURE["asset_declaration"])
    receipt = AssetTransferReceipt.model_validate(
        {**FIXTURE["receipt"], "variant": "dark"}
    )
    with pytest.raises(ValueError):
        validate_transfer_binding(request, "dark", receipt)


def test_zero_history_item_needs_zero_checkpoint_and_recurring_cannot_have_proof():
    raw = deepcopy(FIXTURE["bootstrap"])
    raw["changes"] = raw["changes"][:1]
    raw["one_time_checkpoints"][0]["state"] = {
        "version": 0,
        "head_event_uuid": None,
        "completion_event_uuid": None,
    }
    assert (
        NextSyncBootstrapResponse.model_validate(raw)
        .one_time_checkpoints[0]
        .state.version
        == 0
    )
    raw = deepcopy(FIXTURE["bootstrap"])
    node = raw["changes"][0]["payload"]
    node["activity"].update(
        completion_policy="recurring",
        recurrence_rule={"type": "daily", "schema_version": 1},
    )
    node["appearance"]["icon"]["role"] = "habit.water"
    raw["one_time_checkpoints"] = []
    with pytest.raises(ValueError):
        NextSyncBootstrapResponse.model_validate(raw)


def test_legacy_models_reject_v5_fields_and_pull_validates_immutable_proof():
    for model, name in (
        (PlanNodePayload, "task"),
        (MetricPayload, "metric"),
        (SyncBootstrapResponse, "bootstrap"),
    ):
        with pytest.raises(ValueError):
            model.model_validate(FIXTURE[name])
    change = deepcopy(FIXTURE["bootstrap"]["changes"][1])
    raw = {
        "changes": [change],
        "next_cursor": 7,
        "has_more": False,
        "server_time": FIXTURE["bootstrap"]["server_time"],
    }
    NextSyncPullResponse.model_validate(raw)
    change["payload"]["one_time_state_after"]["head_event_uuid"] = FIXTURE["context"][
        "device_id"
    ]
    with pytest.raises(ValueError):
        NextSyncPullResponse.model_validate(raw)


@pytest.mark.parametrize(
    "model,field",
    [
        ("NextActivityEventPayload", "value"),
        ("NextActivityPayload", "target_value"),
        ("NextMetricPayload", "target_value"),
        ("NextMetricPayload", "target_value_upper"),
    ],
)
def test_published_decimal_strings_keep_protocol_five_syntax(model, field):
    root = Path(__file__).resolve().parents[2]
    schemas = json.loads((root / "contracts/next/openapi.json").read_text())[
        "components"
    ]["schemas"]
    options = schemas[model]["properties"][field]["anyOf"]
    assert any(option["type"] == "number" for option in options)
    (string,) = [option for option in options if option["type"] == "string"]
    pattern = re.compile(string["pattern"])
    for valid in ("0", "0.125", "123.456789"):
        assert pattern.fullmatch(valid)
    for invalid in ("", "not a number", "NaN", "1e3", "+.", "1.2.3"):
        assert not pattern.fullmatch(invalid)


def test_guarded_openapi_is_reproducible_has_no_dangling_refs_and_matches_mounted_routes():
    import subprocess
    import sys
    from src.main import app

    root = Path(__file__).resolve().parents[2]
    result = subprocess.run(
        [
            sys.executable,
            str(root / "backend/scripts/export_next_openapi.py"),
            "--check",
        ],
        capture_output=True,
        text=True,
    )
    assert result.returncode == 0, result.stdout + result.stderr
    document = json.loads((root / "contracts/next/openapi.json").read_text())
    assert (
        document["openapi"] == "3.1.0"
        and document["x-activation-state"] == "first-release"
    )
    # Mounted paths do not establish which protocol a deployed instance accepts.
    live_contract = app.openapi()
    for contract in (live_contract, document):
        context = contract["components"]["schemas"]["ChallengeSourceContext"]
        marker = context["properties"]["legacy_initial"]
        assert "legacy_initial" not in context["required"]
        assert marker["type"] == "boolean"
        assert marker["default"] is False and marker["const"] is False
    live = live_contract["paths"]
    assert "/api/v2/sync/push" not in live
    assert live["/api/v2/sync/rounds/push"]["post"]["requestBody"]["content"][
        "application/json"
    ]["schema"] == {"$ref": "#/components/schemas/RoundSyncPushRequest"}
    for path, operations in live.items():
        if "/appearance/" in path:
            for operation in operations.values():
                assert any(
                    field["name"] == "X-DayForge-Protocol" and field["required"]
                    for field in operation["parameters"]
                )
    for name, methods in document["paths"].items():
        assert set(methods) <= set(live[name])
        for operation in methods.values():
            assert operation["security"] == [{"BearerAuth": []}]
            protocol = [
                item
                for item in operation["parameters"]
                if item["name"] == "X-DayForge-Protocol"
            ]
            assert len(protocol) == 1
            assert protocol[0]["in"] == "header" and protocol[0]["required"]
            assert protocol[0]["schema"]["enum"] == [5]

    for name, methods in document["paths"].items():
        for operation in methods.values():
            context = [
                item
                for item in operation["parameters"]
                if item["name"]
                in {"X-DayForge-Server-Instance", "X-DayForge-Sync-Epoch"}
            ]
            if "/appearance/" in name:
                assert context == []  # Existing body/query context is not duplicated.
            else:
                assert {item["name"] for item in context} == {
                    "X-DayForge-Server-Instance",
                    "X-DayForge-Sync-Epoch",
                }
                assert len(context) == 2
                for item in context:
                    assert item["in"] == "header" and item["required"]
                    assert (
                        item["schema"]["minLength"] == item["schema"]["maxLength"] == 36
                    )
                    assert "a-f" in item["schema"]["pattern"]
    registration = document["components"]["schemas"]["DeviceRegisterRequest"]
    assert {"protocol_version", "challenge_contract"}.issubset(registration["required"])
    assert registration["properties"]["challenge_contract"]["const"] == 1
    assert registration["properties"]["protocol_version"]["const"] == 5

    def visit(value):
        if isinstance(value, dict):
            if "$ref" in value:
                assert value["$ref"].startswith("#/components/schemas/")
                assert value["$ref"].split("/")[-1] in document["components"]["schemas"]
            for item in value.values():
                visit(item)
        elif isinstance(value, list):
            for item in value:
                visit(item)

    visit(document)
    assert {
        "/api/v2/sync/rounds/push",
        "/api/v2/sync/rounds/bootstrap",
        "/api/v2/sync/rounds/changes",
        "/api/v2/appearance/catalog",
        "/api/v2/appearance/quota",
        "/api/v2/appearance/default-pack",
    }.issubset(document["paths"])
