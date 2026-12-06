"""Independent timer protocol evidence for two authenticated physical installations."""
import base64
from contextlib import closing
from datetime import datetime, time, timedelta, timezone
from zoneinfo import ZoneInfo
import hashlib
import json
import sqlite3

from tools.run_command_process_gates import require, sha


PHASES = ("A-start", "B-takeover", "A-fenced", "B-stop", "A-reconcile")
ADDED = {
    "A-start": {"account", "server", "epoch", "installation_a", "device_a", "habit", "round", "session", "start_command", "metric"},
    "B-takeover": {"installation_b", "device_b", "takeover_command"},
    "B-stop": {"stop_command", "observation", "metric_operation"},
}
SHARED = set.union(*ADDED.values())


def instant(text):
    value = datetime.fromisoformat(text.replace("Z", "+00:00"))
    require(value.utcoffset() == timedelta(0), "Expected UTC timer timestamp")
    return value


def wire(report):
    witness = report["timer"]
    encoded = witness["wire_base64"]
    require(isinstance(encoded, str) and 0 < len(encoded) <= 16384, "Missing bounded timer bytes")
    raw = base64.b64decode(encoded, validate=True)
    require(hashlib.sha256(raw).hexdigest() == witness["wire_sha256"], "Timer wire hash differs")
    return json.loads(raw)


def validate_phase(report):
    phase, witness, refs = report["phase"], report["timer"], report["shared"]
    require(report["checks"] == {"fresh_authority": True, "same_installation": True, "known_close": True},
            "Missing timer phase proof")
    if phase == "A-reconcile":
        for key in ("session", "observation", "metric", "start_command"):
            require(witness[key] == refs[key], "Reconciliation targets another timer, metric or original request")
        require(witness["metric_value"] == 12.125 and type(witness["metric_value"]) is float,
                "Wrong local observation")
        for key in ("before_cursor", "after_cursor", "replay_cursor", "before_generation", "after_generation", "replay_generation", "duration_ms"):
            require(type(witness[key]) is int and witness[key] >= 0, "Invalid committed Room witness")
        require(witness["before_cursor"] < witness["after_cursor"] == witness["replay_cursor"]
                and witness["after_generation"] == witness["before_generation"] + 1
                and witness["replay_generation"] >= witness["after_generation"]
                and 60_000 <= witness["duration_ms"] <= 180_000, "Missing single committed mixed page or exact replay")
        warm_days = reported_days(witness)
        require(type(witness.get("started_at_ms")) is int and type(witness.get("ended_at_ms")) is int
                and witness["ended_at_ms"] >= witness["started_at_ms"], "Invalid local timer endpoints")
        cold = witness.get("cold_history")
        require(isinstance(cold, dict) and all(cold.get(k) == refs[k] for k in
                ("session", "round", "metric", "observation", "start_command")),
                "Missing cold history or wrong original identities")
        for key, expected in (("open_segments", 0), ("cursor", witness["replay_cursor"]),
                              ("generation", witness["replay_generation"]), ("duration_ms", witness["duration_ms"]),
                              ("started_at_ms", witness["started_at_ms"]), ("ended_at_ms", witness["ended_at_ms"]),
                              ("original_segment_start_ms", witness["started_at_ms"]),
                              ("terminal_control_generation", 2), ("terminal_next_sequence", 4),
                              ("terminal_command_at_ms", witness["ended_at_ms"])):
            require(type(cold.get(key)) is int and cold[key] == expected, "Cold history or Room cursor differs")
        require("original_segment_end_ms" in cold and cold["original_segment_end_ms"] is None,
                "Missing original open interval or invented takeover time")
        require(type(cold.get("metric_value")) is float and cold["metric_value"] == witness["metric_value"]
                and reported_days(cold) == warm_days, "Cold metric or displayed day allocation differs")
        for key in ("start_proof_sha256", "start_wire_sha256"):
            value = cold.get(key)
            require(isinstance(value, str) and len(value) == 64 and all(c in "0123456789abcdef" for c in value),
                    "Missing cold original start proof")
        require(cold["start_proof_sha256"] == witness.get("start_proof_sha256"), "Cold start receipt changed")
        return
    if phase == "A-fenced":
        require(witness == {"http_status": 409, "code": "CONTROL_LOST", "generation": 1}, "Former controller was not fenced")
        return
    kind = phase.split("-")[1]
    envelope = wire(report)
    [command] = envelope["commands"]
    [context] = envelope["contexts"]
    require(envelope["challenge_contract"] == 1 and envelope["device_id"] == report["device"]
            and command["command_id"] == refs[kind + "_command"] and command["session_id"] == refs["session"]
            and command["command_type"] == kind and context["source_uuid"] == command["command_id"]
            and context["head"] == {"activity_uuid": refs["habit"], "round_uuid": refs["round"], "generation": 0},
            "Wrong timer command identity or round")
    expected = {"start": (1, 0, None), "takeover": (2, 1, 1), "stop": (3, 2, 2)}[kind]
    require((command["sequence"], command["expected_control_generation"], command.get("expected_revision")) == expected,
            "Wrong timer command preconditions")
    if kind == "start":
        require(instant(witness["heartbeat_at"]) > instant(witness["ack_at"]), "No independent A lease renewal")
    else:
        require(witness["generation"] == 2 and witness["replay"] == "already_applied", "Missing exact timer replay")
        if kind == "takeover":
            require(witness["revision"] == 2, "Takeover applied more than once")
        else:
            require(instant(witness["heartbeat_at"]) > instant(witness["before_heartbeat_at"])
                    and type(witness["duration_ms"]) is int and 60_000 <= witness["duration_ms"] <= 180_000,
                    "Missing new controller heartbeat or real duration")
            reported_days(witness)


def reported_days(witness):
    """Canonical positive local-day allocations carried by one physical report."""
    items = witness["allocations"]
    require(isinstance(items, list) and 1 <= len(items) <= 2, "Invalid timer allocation count")
    require(all(isinstance(item, dict) and set(item) == {"date", "zone", "milliseconds"}
                and isinstance(item["date"], str) and isinstance(item["zone"], str)
                and type(item["milliseconds"]) is int and item["milliseconds"] > 0 for item in items),
            "Invalid timer day allocation")
    days = [(item["date"], item["zone"], item["milliseconds"]) for item in items]
    require([d[0] for d in days] == sorted({d[0] for d in days}) and len({d[1] for d in days}) == 1
            and sum(d[2] for d in days) == witness["duration_ms"], "Timer allocation dates, zone or sum differ")
    return days


def day_allocations(segments, zone_name):
    """Split independently verified UTC active intervals at calendar midnights in the birth timezone."""
    zone = ZoneInfo(zone_name)
    totals = {}
    for _, begin, end, _ in segments:
        pos = begin
        while pos < end:
            day = pos.astimezone(zone).date()
            midnight = datetime.combine(day + timedelta(days=1), time.min, tzinfo=zone).astimezone(timezone.utc)
            boundary = min(end, midnight)
            require(pos < boundary, "Invalid timer timezone boundary")
            millis = (boundary - begin) // timedelta(milliseconds=1) - (pos - begin) // timedelta(milliseconds=1)
            if millis:
                totals[day.isoformat()] = totals.get(day.isoformat(), 0) + millis
            pos = boundary
    return [(day, zone_name, value) for day, value in sorted(totals.items())]


def verify_segments(commands, segments, takeover_ms, total_ms):
    """Recompute each closed interval from its own original command timestamps."""
    start, take, stop = commands
    policy = start["start_policy"]
    require(policy == {"target_seconds": 60, "max_duration_seconds": 180, "is_countdown": False},
            "Unexpected forward timer policy")
    cap = policy["max_duration_seconds"] * 1000
    remaining = cap
    expected = []
    for number, (first, last) in enumerate(((start, take), (take, stop)), 1):
        begin = instant(first["occurred_at"])
        observed = (instant(last["occurred_at"]) - begin) // timedelta(milliseconds=1)
        require(observed >= 0, "Timer interval ran backwards")
        duration = min(observed, remaining)
        remaining -= duration
        expected.append((number, begin, begin + timedelta(milliseconds=duration), duration))
    def stored_utc(text):
        value = datetime.fromisoformat(text)
        # SQLite persists UTC without an offset.
        return value.replace(tzinfo=timezone.utc) if value.tzinfo is None else value
    actual = [(seq, stored_utc(begin), stored_utc(end), ms) for seq, begin, end, ms in segments]
    require(actual == expected and takeover_ms == expected[0][3] and total_ms == cap - remaining,
            "Stored segments or receipt duration diverge from the original command times")
    return expected


def terminal_database(path, refs, reports):
    return _database_proof(path, refs, reports, require_reconciliation=True)


def four_phase_checkpoint(source, snapshot, refs, reports):
    """Retain the server/lease evidence even when the original controller later rejects the mixed page."""
    require(not snapshot.exists(), "Timer checkpoint already exists")
    with closing(sqlite3.connect(source.resolve().as_uri() + "?mode=ro", uri=True)) as src:
        with closing(sqlite3.connect(snapshot)) as dest:
            src.backup(dest)
    return _database_proof(snapshot, refs, reports, require_reconciliation=False)


def _database_proof(path, refs, reports, *, require_reconciliation):
    expected_phases = PHASES if require_reconciliation else PHASES[:4]
    require(tuple(r["phase"] for r in reports) == expected_phases, "Incomplete dual timer phases")
    for report in reports:
        validate_phase(report)
    start, takeover, _, stop = reports[:4]
    local = reports[4]["timer"] if require_reconciliation else None
    elapsed, session = stop["timer"]["duration_ms"], refs["session"]
    with closing(sqlite3.connect(f"file:{path}?mode=ro", uri=True)) as db:
        def rows(query, *params):
            return db.execute(query, params).fetchall()

        [(owner,)] = rows("SELECT id FROM users WHERE username='joint-forward' AND public_id=?", refs["account"])
        devices = rows("SELECT id, public_id, installation_id FROM client_devices WHERE user_id=? AND registered_protocol_version=5 "
                       "AND revoked_at IS NULL", owner)
        by_id = {public: (pk, installation) for pk, public, installation in devices}
        require(len(devices) == len(by_id) == 2 and rows("SELECT COUNT(*) FROM client_devices WHERE user_id=?", owner) == [(2,)]
                and refs["device_a"] != refs["device_b"] and refs["installation_a"] != refs["installation_b"],
                "Expected two distinct original device registrations")
        for role in ("a", "b"):
            require(by_id[refs["device_" + role]][1] == refs["installation_" + role], "Timer installation changed")
        a, b = (by_id[refs["device_" + role]][0] for role in ("a", "b"))
        require(rows("SELECT primary_editor_device_id FROM user_sync_policies WHERE user_id=?", owner) == [(a,)],
                "Timer takeover changed the primary editor")

        [(definition,)] = rows("SELECT operation_id FROM sync_operations WHERE user_id=? AND device_id=? AND entity_type='plan_node' "
                              "AND entity_uuid=? AND action='upsert' AND status='applied'", owner, a, refs["habit"])
        [(metric,)] = rows("SELECT operation_id FROM sync_operations WHERE user_id=? AND device_id=? AND entity_type='metric' "
                           "AND entity_uuid=? AND action='upsert' AND status='applied'", owner, a, refs["metric"])
        require(rows("SELECT operation_id FROM sync_operations WHERE user_id=? AND device_id=? AND entity_type='metric_observation' "
                     "AND entity_uuid=? AND action='upsert' AND status='applied'", owner, b, refs["observation"]) ==
                [(refs["metric_operation"],)] and rows("SELECT COUNT(*) FROM sync_operations WHERE user_id=?", owner) == [(3,)],
                "Unexpected operation or originating device")
        require(rows("SELECT o.public_id,m.public_id,o.source_device_public_id,o.value,o.unit,o.note FROM metric_observations o "
                     "JOIN tracked_metrics m ON m.id=o.metric_id AND m.owner_user_id=o.owner_user_id WHERE o.owner_user_id=?", owner)
                == [(refs["observation"], refs["metric"], refs["device_b"], 12.125, "kg", "dual independent")],
                "Missing independent append-only device observation")
        changes = rows("SELECT sequence,entity_type,entity_uuid,operation,origin_device_id,origin_operation_id FROM sync_changes "
                       "WHERE recipient_user_id=? ORDER BY sequence", owner)
        require(len(changes) == 4 and {c[1:] for c in changes[:2]} ==
                {("plan_node", refs["habit"], "upsert", a, definition), ("metric", refs["metric"], "upsert", a, metric)}
                and [c[1:] for c in changes[2:]] ==
                [("metric_observation", refs["observation"], "upsert", b, refs["metric_operation"]),
                 ("activity_event", session, "upsert", b, refs["stop_command"])], "Unexpected mixed page or changed root")
        if local is not None:
            require(local["cold_history"]["start_wire_sha256"] == start["timer"]["wire_sha256"],
                    "Cold Room start bytes differ from A's original start phase")
            require(changes[1][0] <= local["before_cursor"] < changes[2][0]
                    and local["after_cursor"] == changes[-1][0] and local["duration_ms"] == elapsed
                    and rows("SELECT last_pulled_sequence FROM sync_cursors WHERE user_id=? AND device_id=?", owner, a)
                    == [(local["after_cursor"],)], "A did not commit the two peer changes in the reported cursor range")

        commands = rows("SELECT command_id, command_type, device_id, session_public_id, command_sequence, status, "
                        "challenge_context_json, result_json FROM timer_commands WHERE user_id=? ORDER BY command_sequence", owner)
        require(len(commands) == 3, "Expected exactly three original timer receipts")
        frozen = []
        takeover_ms = None
        for receipt, report, device in zip(commands, (start, takeover, stop), (a, b, b), strict=True):
            envelope = wire(report)
            [command] = envelope["commands"]
            frozen.append(command)
            kind = command["command_type"]
            require(receipt[:6] == (command["command_id"], kind, device, session, command["sequence"], "applied"),
                    "Server timer receipt does not match originating installation")
            context, result = json.loads(receipt[6]), json.loads(receipt[7])
            require(context["server_instance_id"] == refs["server"] and context["sync_epoch"] == refs["epoch"]
                    and context["challenge_contract"] == 1 and context["request_kind"] == "timer_command"
                    and context["source"] == envelope["contexts"][0], "Server timer receipt belongs to a different round or replica")
            # Both serializers omit an absent start policy. Compare the actual fields and their UTC instant.
            original = dict(context["original"])
            incoming = dict(command)
            require(instant(original.pop("occurred_at")) == instant(incoming.pop("occurred_at"))
                    and original == incoming and result["command_id"] == command["command_id"]
                    and result["status"] == "applied" and result["session"]["session_id"] == session,
                    "Server receipt differs from original frozen timer bytes")
            if kind == "start":
                require(instant(result["session"]["last_heartbeat_at"]) == instant(start["timer"]["ack_at"]),
                        "Wrong initial heartbeat baseline")
            elif kind == "takeover":
                takeover_ms = result["session"]["active_elapsed_ms"]
                require(instant(result["session"]["last_heartbeat_at"]) == instant(stop["timer"]["before_heartbeat_at"])
                        and instant(start["timer"]["heartbeat_at"]) < instant(result["session"]["last_heartbeat_at"]),
                        "Lease changed during replay or after old-controller denial")
            else:
                require(instant(stop["timer"]["heartbeat_at"]) < instant(result["session"]["last_heartbeat_at"]),
                        "New heartbeat was not observed before terminal command")
                if local is not None:
                    epoch = datetime(1970, 1, 1, tzinfo=timezone.utc)
                    for field in ("started_at", "ended_at"):
                        require(local[field + "_ms"] == (instant(result["session"][field]) - epoch) // timedelta(milliseconds=1),
                                "Room timer endpoints differ from the server terminal receipt")

        [(timer_id, event_id, habit_id, public_habit, controller, generation, revision, sequence, state, duration, timer_uuid)] = rows(
            "SELECT t.id,t.completed_event_id,n.id,n.public_id,t.controller_device_id,t.control_generation,t.revision,"
            "t.next_command_sequence,t.state,t.active_elapsed_ms,t.public_id FROM timer_sessions t JOIN plan_nodes n "
            "ON n.id=t.activity_node_id AND n.owner_user_id=t.owner_user_id WHERE t.owner_user_id=?", owner)
        require((public_habit, controller, generation, revision, sequence, state, duration, timer_uuid)
                == (refs["habit"], b, 2, 3, 4, "completed", elapsed, session), "Terminal timer identity or duration differs")
        require(rows("SELECT id,public_id,activity_node_id,event_type,source_device_public_id,duration_milliseconds "
                     "FROM activity_events WHERE owner_user_id=?", owner)
                == [(event_id, session, habit_id, "duration_session", refs["device_b"], elapsed)], "Duplicate or wrong terminal fact")
        allocations = rows("SELECT local_date,timezone,duration_ms FROM duration_day_allocations WHERE activity_event_id=? "
                           "ORDER BY local_date", event_id)
        segments = rows("SELECT sequence,started_at,ended_at,duration_ms FROM timer_segments WHERE session_id=? ORDER BY sequence", timer_id)
        intervals = verify_segments(frozen, segments, takeover_ms, elapsed)
        zone_name = frozen[0]["timezone"]
        require(zone_name == start["zone"], "Timer timezone differs from original device")
        require(rows("SELECT timezone,local_date FROM activity_events WHERE id=?", event_id) ==
                [(zone_name, instant(frozen[0]["occurred_at"]).astimezone(ZoneInfo(zone_name)).date().isoformat())],
                "Wrong recorded timezone or starting day")
        expected_days = day_allocations(intervals, zone_name)
        require(allocations == expected_days == reported_days(stop["timer"]) and (local is None or reported_days(local) == expected_days),
                "Intervals, original account timezone, server and local day allocations differ")
        bindings = rows("SELECT r.public_id FROM activity_challenge_timer_bindings t JOIN activity_challenge_event_bindings e "
                        "ON e.round_id=t.round_id AND e.owner_user_id=t.owner_user_id AND e.activity_node_id=t.activity_node_id "
                        "JOIN activity_challenge_rounds r ON r.id=t.round_id WHERE t.owner_user_id=? AND t.session_id=? AND e.event_id=?",
                        owner, timer_id, event_id)
        require(bindings == [(refs["round"],)], "Terminal fact does not inherit the original session birth")
    return {"scope": "local_mixed_page_reconciled" if require_reconciliation else "timer_protocol_first_four",
            "database_sha256": sha(path), "session": session, "controller": refs["device_b"], "control_generation": 2,
            "primary_editor": refs["device_a"], "original_commands": 3, "duration_facts": 1, "duration_ms": elapsed,
            "allocations": stop["timer"]["allocations"], "observation": refs["observation"],
            **({"mixed_page_cursor": local["after_cursor"]} if local is not None else {})}
