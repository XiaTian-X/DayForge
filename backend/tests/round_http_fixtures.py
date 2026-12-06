"""Frozen initial-round requests for synthetic fixtures that never restart a challenge."""

from pathlib import Path
import json

from src.v2.challenge_round import initial_round_head


def appearance(role):
    return {
        "icon": {"kind": "role", "role": role},
        "accent_color": "#2196F3",
        "icon_tint": "object",
    }


def initial_push(body, *, captured_recurring=(), one_time_ids=(), affected_heads=None):
    """Require callers to declare prior recurring targets and all affected goal children."""
    contexts = []
    for item in body["operations"]:
        payload = item.get("payload", {})
        activity = None
        if item["entity_type"] == "plan_node":
            if item["entity_uuid"] in captured_recurring or (
                isinstance(payload.get("activity"), dict)
                and payload["activity"].get("completion_policy") == "recurring"
            ):
                activity = item["entity_uuid"]
        elif (
            item["entity_type"] == "activity_event"
            and payload.get("one_time") is None
            and payload.get("activity_uuid") not in one_time_ids
        ):
            activity = payload.get("activity_uuid")
        context = {
            "source_uuid": item["operation_id"],
            "head": initial_round_head(activity).model_dump(mode="json")
            if activity
            else None,
        }
        if affected_heads and item["operation_id"] in affected_heads:
            context["affected_heads"] = [
                initial_round_head(child).model_dump(mode="json")
                for child in affected_heads[item["operation_id"]]
            ]
        contexts.append(context)
    return body | {"challenge_contract": 1, "contexts": contexts}


def initial_timers(body, activity):
    head = initial_round_head(activity).model_dump(mode="json")
    return body | {
        "challenge_contract": 1,
        "contexts": [
            {"source_uuid": item["command_id"], "head": head}
            for item in body["commands"]
        ],
    }


def journey_batch(kind, device):
    path = (
        Path(__file__).resolve().parents[2]
        / "contracts/next/first-release-journey.json"
    )
    return json.loads(path.read_text())[kind] | {"device_id": device}
