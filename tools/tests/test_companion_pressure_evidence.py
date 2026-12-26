"""The offline validator must reject a plausible length with wrong identities, time, or outcome."""
import copy
import unittest
import uuid

from tools.companion_pressure_evidence import validate_pressure
from tools.run_command_process_gates import Failed


def uid():
    return str(uuid.uuid4())


def journey(unknown):
    writes = [[n, n * 2, uid(), uid(), uid(), 1000 * n, "CLOSED"] for n in range(1, 41)]
    if unknown:
        writes[-1][-1] = "FOLLOW_UP_PENDING"
    return {"run": uid(), "nonce": uid(), "pid": 11, "phase": "unknown" if unknown else "add",
            "elapsed_ms": 45_000, "cleaned": True,
            "journey": {"check": [uid(), uid(), uid()], "count": uid(), "total": 40, "unknown": unknown,
                        "checkOrder": 1, "asks": [1, 10, 20, 30, 40], "writes": writes,
                        "poseSamples": [[600, 36], [41030, 0], [41330, 0], [41930, 0]],
                        "checkHeldMs": 500, "checkReleasedMs": 41000, "elapsedMs": 42000}}


class PressureEvidenceTest(unittest.TestCase):
    def test_held_check_and_forty_distinct_closures_or_one_pending(self):
        for unknown in (False, True):
            result = journey(unknown)
            validate_pressure(result["phase"], result)
            with self.assertRaises(Failed):
                validate_pressure("add" if unknown else "unknown", result)

    def test_reject_missing_ask_late_check_and_orphan_count(self):
        result = journey(False)
        for changes in ({"asks": [1, 10, 20, 30]}, {"asks": [True, 10, 20, 30, 40]},
                        {"count": result["journey"]["check"][0]}, {"checkOrder": 3}, {"checkHeldMs": 1001},
                        {"poseSamples": []}, {"checkReleasedMs": 39999}, {"elapsedMs": 45001}, {"writes": result["journey"]["writes"][:-1]}):
            with self.subTest(change=next(iter(changes))), self.assertRaises(Failed):
                validate_pressure("add", dict(result, journey=dict(result["journey"], **changes)))

    def test_reject_reused_id_reordered_gesture_or_misplaced_unknown(self):
        result = journey(True)
        for column in range(7):
            broken = copy.deepcopy(result)
            rows = broken["journey"]["writes"]
            rows[-1][column] = rows[0][column]
            with self.subTest(column=column), self.assertRaises(Failed):
                validate_pressure("unknown", broken)
        rows = result["journey"]["writes"]
        rows[-1][-1], rows[0][-1] = rows[0][-1], rows[-1][-1]
        with self.assertRaises(Failed):
            validate_pressure("unknown", result)
