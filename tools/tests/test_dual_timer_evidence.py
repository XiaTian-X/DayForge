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
