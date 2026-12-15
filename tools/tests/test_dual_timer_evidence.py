"""Host-only failures must never become a two-phone timer pass."""
import base64
import hashlib
import json
from pathlib import Path
import tempfile
import unittest

from tools import dual_timer_evidence as timer
from tools import run_dual_physical_acceptance as dual


class DualTimerEvidenceTest(unittest.TestCase):
    def test_timer_and_count_admissions_do_not_cross_authorize(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            path = root / "admission.json"
            for mode in (False, True):
                phases = dual.PHASES if mode else timer.PHASES
                path.write_text(json.dumps({"format": "dual-physical-admission/v2", "apis": {"A": 35, "B": 36},
                                            "phases": phases}))
                with self.subTest(timer=mode), self.assertRaisesRegex(dual.P.Failed, "Wrong fixed dual scope"):
                    dual.load_admission(path, dual.sha(path), root, timer_mode=mode)

    def test_old_heartbeat_requires_the_control_lost_response(self):
        report = {"phase": "A-fenced", "shared": {}, "checks": {"fresh_authority": True, "same_installation": True, "known_close": True}}
        original = {"http_status": 409, "code": "CONTROL_LOST", "generation": 1}
        timer.validate_phase(report | {"timer": original})
        for change in ({"http_status": 200}, {"code": "REVISION_CONFLICT"}, {"generation": 2}):
            with self.subTest(change=change), self.assertRaisesRegex(dual.P.Failed, "not fenced"):
                timer.validate_phase(report | {"timer": original | change})

    def test_takeover_replay_is_bound_to_its_original_bytes_round_device_and_generation(self):
        head = {"activity_uuid": "habit", "round_uuid": "round", "generation": 0}
        command = {"command_id": "cmd", "session_id": "session", "command_type": "takeover", "sequence": 2,
                   "expected_control_generation": 1, "expected_revision": 1}
        source = {"source_uuid": "cmd", "head": head}
        body = {"challenge_contract": 1, "device_id": "b", "contexts": [source], "commands": [command]}
        report = {"phase": "B-takeover", "device": "b", "shared": {"round": "round", "habit": "habit", "session": "session", "takeover_command": "cmd"},
                  "checks": {"fresh_authority": True, "same_installation": True, "known_close": True}}

        def witness(envelope):
            raw = json.dumps(envelope).encode()
            return {"wire_sha256": hashlib.sha256(raw).hexdigest(), "wire_base64": base64.b64encode(raw).decode(),
                    "generation": 2, "revision": 2, "replay": "already_applied"}
        good = witness(body)
        timer.validate_phase(report | {"timer": good})
        invalid = [good | {k: v} for k, v in (("wire_sha256", "0"*64), ("generation", 1), ("revision", 3), ("replay", "applied"))]
        invalid.extend(witness(body | change) for change in (
            {"device_id": "a"}, {"contexts": [source | {"head": head | {"round_uuid": "new-round"}}]},
            {"commands": [command | {"command_id": "replacement"}]}, {"commands": [command | {"expected_revision": 2}]},
        ))
        for changed in invalid:
            with self.subTest(changed=changed), self.assertRaises(dual.P.Failed):
                timer.validate_phase(report | {"timer": changed})

    def test_reconciliation_requires_one_commit_both_peer_ids_and_a_stable_replay_cursor(self):
        shared = {"metric": "metric", "observation": "reading", "session": "timer", "start_command": "start", "round": "round"}
        report = {"phase": "A-reconcile", "device": "a", "shared": shared,
                  "checks": {"fresh_authority": True, "same_installation": True, "known_close": True}}
        good = shared | {"metric_value": 12.125, "before_cursor": 2, "after_cursor": 4, "replay_cursor": 4,
                         "before_generation": 7, "after_generation": 8, "replay_generation": 9, "duration_ms": 61000,
                         "start_proof_sha256": "a" * 64, "started_at_ms": 1000, "ended_at_ms": 62000,
                         "allocations": [{"date": "2026-12-06", "zone": "Asia/Shanghai", "milliseconds": 61000}]}
        cold = shared | {"cursor": 4, "generation": 9, "open_segments": 0, "metric_value": 12.125, "duration_ms": 61000,
                         "allocations": good["allocations"], "start_proof_sha256": "a" * 64, "start_wire_sha256": "b" * 64,
                         "started_at_ms": 1000, "ended_at_ms": 62000, "original_segment_start_ms": 1000,
                         "original_segment_end_ms": None, "terminal_control_generation": 2,
                         "terminal_next_sequence": 4, "terminal_command_at_ms": 62000}
        with self.assertRaisesRegex(dual.P.Failed, "Missing cold history"):
            timer.validate_phase(report | {"timer": good})
        good["cold_history"] = cold
        timer.validate_phase(report | {"timer": good})
        for change in ({"observation": "another"}, {"session": "other"}, {"metric": "other"},
                       {"metric_value": 12}, {"before_cursor": 4}, {"replay_cursor": 5},
                       {"after_generation": 9}, {"after_generation": True}, {"duration_ms": 60999}):
            with self.subTest(change=change), self.assertRaises(dual.P.Failed):
                timer.validate_phase(report | {"timer": good | change})
        for change in ({"open_segments": 1}, {"open_segments": False}, {"round": "other"}, {"observation": "other"},
                       {"cursor": 3}, {"generation": 8}, {"ended_at_ms": 62001}, {"metric_value": 10.125}, {"start_proof_sha256": "c" * 64},
                       {"original_segment_start_ms": 1001}, {"original_segment_end_ms": 61000}, {"terminal_control_generation": 1},
                       {"terminal_next_sequence": 2}, {"terminal_command_at_ms": 61999},
                       {"start_wire_sha256": ""}, {"allocations": [cold["allocations"][0] | {"date": "2026-12-07"}]}):
            with self.subTest(cold=change), self.assertRaises(dual.P.Failed):
                timer.validate_phase(report | {"timer": good | {"cold_history": cold | change}})
        with self.assertRaisesRegex(dual.P.Failed, "Missing original open interval"):
            timer.validate_phase(report | {"timer": good | {"cold_history": {k: v for k, v in cold.items() if k != "original_segment_end_ms"}}})
        with self.assertRaisesRegex(dual.P.Failed, "Incomplete dual timer phases"):
            timer.terminal_database(Path("never-opened.sqlite"), shared,
                                    [{"phase": phase} for phase in timer.PHASES[:4]])

    def test_per_day_allocation_uses_original_zone_and_both_active_segments_across_midnight(self):
        start = timer.instant("2026-12-06T15:59:44.125Z")
        take = timer.instant("2026-12-06T15:59:59.458Z")
        stop = timer.instant("2026-12-06T16:00:45.810Z")
        expected = [("2026-12-06", "Asia/Shanghai", 15875), ("2026-12-07", "Asia/Shanghai", 45810)]
        segments = [(1, start, take, 15333), (2, take, stop, 46352)]
        self.assertEqual(timer.day_allocations(segments, "Asia/Shanghai"), expected)
        self.assertEqual(timer.day_allocations(segments, "UTC"), [("2026-12-06", "UTC", 61685)])
        records = [{"date": d, "zone": z, "milliseconds": ms} for d, z, ms in expected]
        self.assertEqual(timer.reported_days({"duration_ms": 61685, "allocations": records}), expected)
        for rows in ([records[0], records[0]], list(reversed(records)), [records[1]],
                     [records[0] | {"zone": "UTC"}, records[1]], [records[0] | {"milliseconds": 0}, records[1]]):
            with self.subTest(rows=rows), self.assertRaises(dual.P.Failed):
                timer.reported_days({"duration_ms": 61685, "allocations": rows})

    def test_segment_times_reject_loss_of_the_first_controller_even_with_the_same_sum(self):
        def at(value):
            return "2026-12-06T" + value + "Z"
        start = {"occurred_at": at("01:00:00.125"), "start_policy": {"target_seconds": 60, "max_duration_seconds": 180, "is_countdown": False}}
        take = {"occurred_at": at("01:00:15.458")}
        stop = {"occurred_at": at("01:01:01.810")}
        rows = [(1, start["occurred_at"], take["occurred_at"], 15333), (2, take["occurred_at"], stop["occurred_at"], 46352)]
        timer.verify_segments([start, take, stop], rows, 15333, 61685)
        shifted = [(1, start["occurred_at"], start["occurred_at"], 0),
                   (2, take["occurred_at"], at("01:01:17.143"), 61685)]
        for altered, taken, total in ((shifted, 0, 61685), (rows, 0, 61685), (rows, 15333, 61000)):
            with self.subTest(rows=altered, taken=taken, total=total), self.assertRaises(dual.P.Failed):
                timer.verify_segments([start, take, stop], altered, taken, total)
        late_stop = {"occurred_at": at("01:05:00.999")}
        limited = [rows[0], (2, take["occurred_at"], at("01:03:00.125"), 164667)]
        timer.verify_segments([start, take, late_stop], limited, 15333, 180000)
