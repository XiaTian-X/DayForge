"""Generate the NOT-YET-ACTIVE v5 delta for guarded production handlers."""

import argparse
import json
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "backend"))

from pydantic.json_schema import models_json_schema  # noqa: E402
from src.v2.asset_api_contract import (  # noqa: E402
    AssetDeclaration,
    AssetRecord,
    AssetTransferReceipt,
    DefaultPackState,
    DefaultPackUpdate,
    PackDeclaration,
    AppearanceQuota,
    AppearanceCatalogPage,
)
from src.v2.next_sync_contract import (  # noqa: E402
    NextSyncPushRequest,
    NextDeviceRegisterRequest,
    NextSyncPushResponse,
    NextSyncPullResponse,
    NextSyncBootstrapResponse,
    NextPlanNodePayload,
    NextMetricPayload,
    NextActivityEventPayload,
)
from src.v2.schemas import (  # noqa: E402
    DeviceResponse,
    DeviceEditingUpdate,
    ActiveTimerResponse,
    TimerCommandBatchRequest,
    TimerCommandBatchResponse,
    TimerHeartbeatRequest,
    TimerHeartbeatResponse,
)
from src.v2.replica_context import INSTANCE_HEADER, EPOCH_HEADER  # noqa: E402
from src.v2.recovery_snapshot_contract import ReplicaRecoveryPreviewResponse  # noqa: E402
from src.v2.challenge_sync_contract import (  # noqa: E402
    RoundSyncPushRequest,
    RoundSyncPushResponse,
    RoundSyncPullResponse,
    RoundSyncBootstrapResponse,
    RoundTimerCommandBatchRequest,
    RoundTimerCommandBatchResponse,
    RoundActiveTimerResponse,
)

OUTPUT = ROOT / "contracts/next/openapi.json"
MODELS = (
    AssetDeclaration,
    AssetRecord,
    AssetTransferReceipt,
    DefaultPackState,
    DefaultPackUpdate,
    PackDeclaration,
    AppearanceQuota,
    AppearanceCatalogPage,
    NextSyncPushRequest,
    NextDeviceRegisterRequest,
    DeviceResponse,
    DeviceEditingUpdate,
    ActiveTimerResponse,
    TimerCommandBatchRequest,
    TimerCommandBatchResponse,
    TimerHeartbeatRequest,
    TimerHeartbeatResponse,
    NextSyncPushResponse,
    NextSyncPullResponse,
    NextSyncBootstrapResponse,
    NextPlanNodePayload,
    NextMetricPayload,
    NextActivityEventPayload,
    RoundSyncPushRequest,
    RoundSyncPushResponse,
    RoundSyncPullResponse,
    RoundSyncBootstrapResponse,
    RoundTimerCommandBatchRequest,
    RoundTimerCommandBatchResponse,
    RoundActiveTimerResponse,
    ReplicaRecoveryPreviewResponse,
)


def reference(model):
    return {"$ref": f"#/components/schemas/{model.__name__}"}


def parameter(name, where="query", *, required=True, schema=None):
    return {
        "name": name,
        "in": where,
        "required": required,
        "schema": schema or {"type": "string", "format": "uuid"},
    }


def operation(
    summary, response, *, request=None, parameters=(), binary=False, replica=False
):
    replica_parameters = (
        [
            parameter(
                name,
                "header",
                schema={
                    "type": "string",
                    "format": "uuid",
                    "pattern": r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$",
                    "minLength": 36,
                    "maxLength": 36,
                },
            )
            for name in (INSTANCE_HEADER, EPOCH_HEADER)
        ]
        if replica
        else []
    )
    result = {
        "summary": summary,
        "security": [{"BearerAuth": []}],
        "parameters": [
            parameter(
                "X-DayForge-Protocol", "header", schema={"type": "integer", "enum": [5]}
            ),
            *replica_parameters,
            *parameters,
        ],
        "responses": {
            "200": {
                "description": "Success after durable acknowledgement; immutable retries return the same identity",
                "content": {"application/json": {"schema": reference(response)}},
            },
            "401": {"description": "Authentication required"},
            "403": {"description": "Account or device capability denied"},
            "404": {
                "description": "Asset/pack not found in the authenticated account; other accounts are indistinguishable"
            },
            "409": {
                "description": "Identity/content conflict, stale server epoch, or pending content; inspect detail.code"
            },
            "413": {"description": "Streaming or account quota limit exceeded"},
            "422": {"description": "Invalid metadata, content or path binding"},
            "426": {"description": "Protocol v5 is not active/supported"},
            "503": {
                "description": "Transient failure; retain original identity and retry after backoff"
            },
        },
    }
    if request is not None:
        result["requestBody"] = {
            "required": True,
            "content": {"application/json": {"schema": reference(request)}},
        }
    if binary:
        result["requestBody"] = {
            "required": True,
            "content": {
                media: {"schema": {"type": "string", "format": "binary"}}
                for media in ("application/octet-stream", "image/png", "image/svg+xml")
            },
        }
    return result


def rendered_contract():
    _, schemas = models_json_schema(
        [(model, "validation") for model in MODELS],
        ref_template="#/components/schemas/{model}",
    )
    scope = [
        parameter(key) for key in ("device_id", "server_instance_id", "sync_epoch")
    ]
    asset_path = [parameter("asset_id", "path")]
    variant_path = asset_path + [
        parameter(
            "variant", "path", schema={"type": "string", "enum": ["light", "dark"]}
        )
    ]
    pack_path = [
        parameter("pack_id", "path"),
        parameter(
            "revision",
            "path",
            schema={"type": "integer", "minimum": 1, "maximum": 2147483647},
        ),
    ]
    integer = {"type": "integer", "minimum": 0, "maximum": 9223372036854775807}
    paths = {
        "/api/v2/devices/register": {
            "post": operation(
                "Explicit v5 registration bound to the captured replica; no existing device proof is required",
                DeviceResponse,
                request=NextDeviceRegisterRequest,
                replica=True,
            )
        },
        "/api/v2/timers/commands": {
            "post": operation(
                "Full timer commands; replay namespace includes protocol and captured replica",
                TimerCommandBatchResponse,
                request=TimerCommandBatchRequest,
                replica=True,
            )
        },
        "/api/v2/timers/active": {
            "get": operation(
                "Read the active timer from the captured replica",
                ActiveTimerResponse,
                parameters=[parameter("device_id")],
                replica=True,
            )
        },
        "/api/v2/timers/{session_id}": {
            "get": operation(
                "Read owned timer status from the captured replica",
                ActiveTimerResponse,
                parameters=[parameter("session_id", "path"), parameter("device_id")],
                replica=True,
            )
        },
        "/api/v2/timers/{session_id}/heartbeat": {
            "post": operation(
                "Heartbeat with unchanged control-generation rules and captured replica",
                TimerHeartbeatResponse,
                request=TimerHeartbeatRequest,
                parameters=[parameter("session_id", "path")],
                replica=True,
            )
        },
        "/api/v2/sync/push": {
            "post": operation(
                "v5 sync push; payload type is selected by entity_type, not client metadata",
                NextSyncPushResponse,
                request=NextSyncPushRequest,
                replica=True,
            )
        },
        "/api/v2/sync/bootstrap": {
            "get": operation(
                "One snapshot of facts, task checkpoints and cursor",
                NextSyncBootstrapResponse,
                parameters=[parameter("device_id")],
                replica=True,
            )
        },
        "/api/v2/sync/changes": {
            "get": operation(
                "Immutable incremental facts; task state is not a structural revision",
                NextSyncPullResponse,
                parameters=[
                    parameter("device_id"),
                    parameter("cursor", schema=integer),
                    parameter(
                        "limit",
                        required=False,
                        schema={"type": "integer", "minimum": 1, "maximum": 1000},
                    ),
                ],
                replica=True,
            )
        },
        "/api/v2/appearance/assets/{asset_id}": {
            "put": operation(
                "Declare immutable asset metadata and reserve account quota; requires structure.write",
                AssetRecord,
                request=AssetDeclaration,
                parameters=asset_path,
            ),
            "get": operation(
                "Read owned metadata and advisory availability; requires sync.read",
                AssetRecord,
                parameters=asset_path + scope,
            ),
        },
        "/api/v2/appearance/packs/{pack_id}/versions/{revision}": {
            "put": operation(
                "Declare immutable pack version; all asset descriptors must exactly match owned declarations; requires structure.write",
                PackDeclaration,
                request=PackDeclaration,
                parameters=pack_path,
            ),
            "get": operation(
                "Read owned immutable pack version; requires sync.read",
                PackDeclaration,
                parameters=pack_path + scope,
            ),
        },
        "/api/v2/appearance/catalog": {
            "get": operation(
                "Append-only owned metadata, frozen through_sequence; never a cross-account hash lookup",
                AppearanceCatalogPage,
                parameters=scope
                + [
                    parameter(
                        "after", required=False, schema={**integer, "default": 0}
                    ),
                    parameter("through", required=False, schema=integer),
                    parameter(
                        "limit",
                        required=False,
                        schema={
                            "type": "integer",
                            "minimum": 1,
                            "maximum": 100,
                            "default": 100,
                        },
                    ),
                ],
            )
        },
        "/api/v2/appearance/quota": {
            "get": operation(
                "Account reservations include pending uploads; lowering limits does not erase existing metadata",
                AppearanceQuota,
                parameters=scope,
            )
        },
        "/api/v2/appearance/default-pack": {
            "get": operation(
                "Read the account default pack and current device role",
                DefaultPackState,
                parameters=scope,
            ),
            "put": operation(
                "The primary editor sets or clears the account default using its expected version",
                DefaultPackState,
                request=DefaultPackUpdate,
            ),
        },
    }
    for suffix, method, summary, management_request in (
        (
            "/make-primary",
            "post",
            "Select an owned interactive device as primary",
            None,
        ),
        (
            "/editing",
            "patch",
            "Change editing permission on an owned device",
            DeviceEditingUpdate,
        ),
        ("", "delete", "Revoke an owned device", None),
    ):
        management = operation(
            summary,
            DeviceResponse,
            request=management_request,
            parameters=[parameter("device_id", "path")],
            replica=True,
        )
        responses = management["responses"]
        for code in ("403", "413"):
            responses.pop(code, None)
        responses["400"] = {
            "description": "Invalid replica context or requested permission change"
        }
        responses["409"] = {"description": "Server instance or recovery epoch mismatch"}
        responses["404"] = {"description": "No active owned device"}
        responses["422"] = {
            "description": "Invalid path, ambiguous JSON or invalid permission value"
        }
        responses["503"] = {
            "description": "Database busy. Recheck current permissions before retrying"
        }
        if method == "delete":
            del responses["200"]
            responses["204"] = {"description": "Device revoked"}
        else:
            responses["200"]["description"] = (
                "Current permissions after the committed change"
            )
        paths["/api/v2/devices/{device_id}" + suffix] = {method: management}

    upload = operation(
        "Bounded validated bytes; requires structure.write; no database transaction across streaming/decode; reauthorize before finalization",
        AssetTransferReceipt,
        parameters=variant_path + scope,
        binary=True,
    )
    download = operation(
        "Owned asset variant only; never an arbitrary URL or bare hash; requires sync.read",
        AssetTransferReceipt,
        parameters=variant_path + scope,
    )
    download["responses"]["200"] = {
        "description": "Verified original bytes; private, no-store; declared media type, hash and length must match. Missing dark is 404, not an implicit light redirect.",
        "headers": {
            "Cache-Control": {
                "schema": {"type": "string", "const": "private, no-store"}
            },
            "X-Content-Type-Options": {
                "schema": {"type": "string", "const": "nosniff"}
            },
        },
        "content": {
            media: {"schema": {"type": "string", "format": "binary"}}
            for media in ("image/png", "image/svg+xml")
        },
    }
    paths["/api/v2/appearance/assets/{asset_id}/content/{variant}"] = {
        "put": upload,
        "get": download,
    }
    profile_scope = [
        parameter("device_id"),
        parameter("challenge_contract", schema={"type": "string", "const": "1"}),
    ]
    for path, method, response, request, parameters in (
        (
            "/api/v2/sync/rounds/push",
            "post",
            RoundSyncPushResponse,
            RoundSyncPushRequest,
            [],
        ),
        (
            "/api/v2/sync/rounds/bootstrap",
            "get",
            RoundSyncBootstrapResponse,
            None,
            profile_scope,
        ),
        (
            "/api/v2/sync/rounds/changes",
            "get",
            RoundSyncPullResponse,
            None,
            [
                *profile_scope,
                parameter("cursor", required=False, schema=integer),
                parameter(
                    "limit",
                    required=False,
                    schema={"type": "integer", "minimum": 1, "maximum": 1000},
                ),
            ],
        ),
        (
            "/api/v2/timers/rounds/commands",
            "post",
            RoundTimerCommandBatchResponse,
            RoundTimerCommandBatchRequest,
            [],
        ),
        (
            "/api/v2/timers/rounds/active",
            "get",
            RoundActiveTimerResponse,
            None,
            profile_scope,
        ),
        (
            "/api/v2/timers/rounds/session/{session_id}",
            "get",
            RoundActiveTimerResponse,
            None,
            [*profile_scope, parameter("session_id", "path")],
        ),
    ):
        value = operation(
            "Explicit challenge contract 1; shared original receipts and durable birth evidence; not default activation",
            response,
            request=request,
            parameters=parameters,
            replica=True,
        )
        value["x-dayforge-challenge-contract"] = 1
        paths[path] = {method: value}
    preview = operation(
        "Read-only current-scope recovery candidate; no registration, cursor or token-use writes; never an activation ticket",
        ReplicaRecoveryPreviewResponse,
        parameters=[
            *profile_scope,
            parameter(
                "installation_id",
                schema={"type": "string", "minLength": 1, "maxLength": 255},
            ),
            parameter(
                "include_materials",
                required=False,
                schema={"type": "string", "enum": ["1"]},
            ),
            parameter("pack_id", required=False),
            parameter(
                "pack_revision",
                required=False,
                schema={"type": "string", "pattern": "^[1-9][0-9]{0,9}$"},
            ),
        ],
        replica=True,
    )
    preview["x-dayforge-challenge-contract"] = 1
    preview["responses"]["200"]["description"] = (
        "Authenticated complete snapshot and unfinished timer in one read transaction; no activation authority"
    )
    preview["responses"]["200"]["headers"] = {
        "Cache-Control": {"schema": {"type": "string", "const": "private, no-store"}}
    }
    paths["/api/v2/sync/rounds/recovery-preview"] = {"get": preview}
    document = {
        "openapi": "3.1.0",
        "info": {
            "title": "DayForge v5 appearance and one-time delta (NOT ACTIVE)",
            "version": "5-planned",
            "description": "Guarded production registration/sync/timer/appearance handlers are mounted, but the default and advertised server protocol remain v4. Activation requires coordinated backend/Android release and an explicitly confirmed empty baseline. Authentication remains in ../openapi.json. V5 registration and every sync/timer request require a single exact protocol header plus captured canonical server-instance/epoch headers. Fresh v5 timer starts require their original start_policy; existing receipts and v4 commands retain their original fingerprints. Appearance retains its existing body/query replica context. See D-014, D-016 and APPEARANCE_CONTRACT.md. Mounted handlers do not establish coordinated v5 activation or client readiness.",
        },
        "x-activation-state": "planned",
        "paths": paths,
        "components": {
            "schemas": schemas["$defs"],
            "securitySchemes": {
                "BearerAuth": {"type": "http", "scheme": "bearer"},
            },
        },
    }
    return json.dumps(document, ensure_ascii=False, indent=2, sort_keys=True) + "\n"


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    rendered = rendered_contract()
    if args.check:
        return 0 if OUTPUT.is_file() and OUTPUT.read_text() == rendered else 1
    OUTPUT.write_text(rendered)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
