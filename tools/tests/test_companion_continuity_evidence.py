"""Pure receipt fixtures. No ADB, timers or Android build are needed."""
from copy import deepcopy
import hashlib
import json
import unittest
import uuid

from tools.companion_continuity_evidence import (
    CONTINUITY_PHASES, READING_FRAMES, validate_continuity, validate_reading,
)
from tools.run_command_process_gates import Failed


def identifier(n):
    return str(uuid.UUID(int=n))


RUN, NONCE = identifier(1), identifier(2)


def stamp(name):
    return hashlib.sha256(name.encode()).hexdigest()


def raw(body):
    return json.dumps(body, indent=1).encode() + b"\n"


def recovery_fixture():
    previous = []
    for i, phase in enumerate(("check", "running", "paused", "settled", "confirmed", "restored")):
        before = deepcopy(previous[-1][0]["after"]) if previous else None
        if i == 1:
            before["album"] = ["CHECK"]
        if i == 5:
            before["album"] = ["TIMER", "CHECK"]
        actor = [None, "CAT", "CAT", "CAT", "PANDA", "PANDA"][i]
        after = dict(
            queue=stamp(f"outbox-{min(i, 4)}"), facts=stamp("check-in"), timer=stamp(f"timer-{min(i, 3)}"),
            selection=stamp(str(actor)), wear=stamp("leaf") if actor else None, actor=actor,
            mode="FULL" if actor else "OFF", session=identifier(4) if i else None,
            commands=["start", "pause", "resume", "stop"][:[0, 1, 2, 4, 4, 4][i]],
            state=["none", "running", "paused", "stopped", "stopped", "stopped"][i],
            goal=["none", "none", "none", "pending", "resolved", "resolved"][i],
            millis=[0, 0, 18_321, 61_034, 61_034, 61_034][i], allocated=61_034 if i >= 3 else 0,
            album=[None, ["CHECK"], ["CHECK"], ["CHECK"], None, ["TIMER", "CHECK"]][i],
        )
        entry = dict(run=RUN, nonce=NONCE, phase=phase, pid=101 + i, prior_pids=list(range(101, 101 + i)),
                     previous_sha256=previous[-1][1] if previous else None, identity=stamp("replica"),
                     check_fact=identifier(3), before=before, after=after)
        previous.append((entry, hashlib.sha256(raw(entry)).hexdigest()))
    return previous


def reading_fixture():
    touches = []
    for seconds, names in (
        (0, "start ask-start ask-repeat close-start"), (82, "ask-motion close-motion"),
        (86, "filter open-filtered ask-filtered close-filtered hide-filtered"),
        (96, "goals open-goals ask-goals close-goals hide-goals home unfilter count"),
        (748, "ask-middle pause ask-paused close-paused resume ask-resumed close-resumed"),
        (1448, "ask-end close-end"),
    ):
        for index, name in enumerate(names.split()):
            t = (600 + seconds + index * 2) * 1_000_000_000
            touches.append(dict(event=name, down_ns=t, up_ns=t + 10_000_000))
    frames = dict.fromkeys("focus replied filtered goals returned middle resumed end".split(), stamp("focused"))
    frames.update(idle=stamp("idle"), paused=stamp("rest"), stopped=stamp("idle"), motion=stamp("moving"))
    return dict(run=RUN, nonce=NONCE, pid=301, session=identifier(5),
                actor="CAT", temperament="CALM", commands=["start", "pause", "resume", "stop"],
                command_ids=[identifier(i) for i in range(6, 10)], segments_ms=[750_000, 750_000],
                elapsed_ms=1_507_000, paused_ms=6_000, active_ms=1_500_000, allocated_ms=1_500_000,
                stop="AUTOMATIC", count_facts=1, count_outbox=1, count_command=identifier(10),
                due_ms=2_106_000, stop_end_ns=2_107_000_000_000, stop_shown_ns=2_113_000_000_000,
                count_end_ns=714_000_000_000, count_shown_ns=722_000_000_000,
                count_fact=identifier(11), count_request=identifier(12), background_ms=2_250,
                questions="start repeat motion filtered goals middle paused resumed end".split(),
                frames=frames, touches=touches, motion_at_ms=75_000, motion_pixels=21, motion_to_touch_ns=5_000_000,
                motion_still_to_touch_ns=70_000_000,
                samples=[84_500, 109_000, 115_000, *range(175_000, 735_000, 60_000), 735_001,
                         754_000, 757_000, *range(815_000, 1_440_000, 60_000), 1_440_000, 1_446_000])


class ContinuityReceiptTest(unittest.TestCase):
    def setUp(self):
        self.chain = recovery_fixture()

    def test_all_six_receipts_link_original_bytes(self):
        history = []
        self.assertEqual(CONTINUITY_PHASES, tuple(entry["phase"] for entry, _ in self.chain))
        for expected in self.chain:
            body = expected[0]
            actual = validate_continuity(raw(body), RUN, NONCE, body["pid"], history)
            self.assertEqual(expected, actual)
            history.append(actual)
        with self.assertRaises(Failed):
            validate_continuity(raw(history[-1][0]), RUN, NONCE, 106, history)

    def test_process_chain(self):
        for key, wrong in (("run", NONCE), ("nonce", RUN), ("identity", stamp("other account")),
                           ("check_fact", identifier(8)), ("phase", "restored"), ("prior_pids", [102, 101]),
                           ("prior_pids", [101, 102.0]), ("previous_sha256", stamp("stale")), ("pid", 103.0),
                           ("pid", 101), ("invented", None), ("before", None)):
            with self.subTest(key=key, wrong=wrong), self.assertRaises(Failed):
                entry = dict(self.chain[2][0], **{key: wrong})
                validate_continuity(raw(entry), RUN, NONCE, 101 if wrong == 101 else 103, self.chain[:2])
        with self.assertRaises(Failed):
            validate_continuity(raw(self.chain[0][0]), RUN, NONCE, 999, [])
        with self.assertRaises(Failed):
            validate_continuity(raw(self.chain[0][0]).replace(b'"album":', b'"album": null, "album":'), RUN, NONCE, 101, [])

    def test_cold_state_and_transitions(self):
        for i, field, key, wrong in (
            (0, "after", "allocated", False), (0, "after", "wear", stamp("automatic")),
            (1, "before", "millis", False), (1, "before", "album", None), (1, "before", "queue", stamp("lost")),
            (1, "after", "mode", "OFF"), (1, "after", "state", "stopped"), (1, "after", "millis", 1),
            (2, "before", "selection", stamp("lost")), (2, "after", "commands", ["start", "pause", "pause"]),
            (2, "after", "millis", 0), (2, "after", "timer", stamp("timer-1")), (2, "after", "wear", stamp("other")),
            (3, "before", "millis", 18_322), (3, "before", "session", identifier(8)), (3, "after", "session", identifier(8)),
            (3, "after", "goal", "resolved"), (3, "after", "album", ["TIMER", "CHECK"]),
            (3, "after", "commands", ["start", "pause", "stop"]), (3, "after", "allocated", 61_033),
            (4, "before", "goal", "resolved"), (4, "after", "actor", "CAT"), (4, "after", "album", ["TIMER", "CHECK"]),
            (4, "after", "queue", stamp("outbox-3")), (4, "after", "timer", stamp("changed")),
            (5, "before", "album", ["CHECK"]), (5, "after", "facts", stamp("lost")),
            (5, "after", "album", ["CHECK", "TIMER"]), (5, "after", "selection", stamp("changed")),
        ):
            with self.subTest(i=i, field=field, key=key), self.assertRaises(Failed):
                entry = deepcopy(self.chain[i][0])
                entry[field][key] = wrong
                validate_continuity(raw(entry), RUN, NONCE, 101 + i, self.chain[:i])

    def test_invalid_settled_and_rewritten_durations(self):
        for index, duration in ((3, 59_999), (3, 180_001), (4, 61_035)):
            with self.subTest(index=index, duration=duration), self.assertRaises(Failed):
                entry = deepcopy(self.chain[index][0])
                entry["after"].update(millis=duration, allocated=duration)
                validate_continuity(raw(entry), RUN, NONCE, entry["pid"], self.chain[:index])


class LongReadingReceiptTest(unittest.TestCase):
    def test_realistic_clock_and_repeated_stable_poses(self):
        body = reading_fixture()
        self.assertCountEqual(READING_FRAMES, body["frames"])
        self.assertEqual(validate_reading(raw(body), RUN, NONCE, 301, []),
                         (body, hashlib.sha256(raw(body)).hexdigest()))

    def test_no_foreign_receipts_or_duplicate_fields(self):
        encoded = raw(reading_fixture())
        with self.assertRaises(Failed):
            validate_reading(encoded, RUN, NONCE, 301, recovery_fixture())
        for data in (encoded.replace(b'"pid":', b'"pid": 301, "pid":'),
                     encoded.replace(b'"event":', b'"event": "other", "event":'),
                     b"\xff", b"null", encoded[:-3]):
            with self.subTest(prefix=data[:10]), self.assertRaises(Failed):
                validate_reading(data, RUN, NONCE, 301, [])

    def test_invalid_business_or_timing(self):
        body = reading_fixture()
        for key, wrong in (
            ("pid", 302), ("actor", "PANDA"), ("temperament", "OTHER"), ("stop", "SCREEN"),
            ("commands", ["start", "stop"]), ("command_ids", [identifier(6)] * 4),
            ("count_command", "missing"), ("count_facts", True), ("count_outbox", 2),
            ("count_request", body["session"]), ("count_fact", body["command_ids"][0]),
            ("active_ms", 1_500_000.0), ("allocated_ms", 1_499_999), ("segments_ms", [700_000, 800_000]),
            ("due_ms", 2_107_001), ("stop_end_ns", 2_121_001_000_000),
            ("stop_shown_ns", 2_119_000_000_001), ("stop_shown_ns", 2_106_999_999_999),
            ("segments_ms", [750_000, 749_999]), ("paused_ms", 0), ("background_ms", -1), ("background_ms", 1_999), ("background_ms", 3_001),
            ("elapsed_ms", 1_505_999), ("samples", []), ("samples", [80_000, 738_000, 1_448_000]),
            ("samples", body["samples"] + [1_500_000]), ("samples", body["samples"] + [1_000]),
            ("motion_still_to_touch_ns", 440_000_001), ("motion_still_to_touch_ns", 5_000_000),
            ("frames", dict(body["frames"], replied=stamp("rest"))), ("motion_pixels", False), ("motion_at_ms", 69_999), ("motion_to_touch_ns", 1_080_000_001),
            ("questions", body["questions"][1:]), ("touches", body["touches"][:-1]),
            ("frames", dict(body["frames"], goals="bad")), ("frames", dict(body["frames"], middle=stamp("idle"))),
            ("frames", dict(body["frames"], motion=stamp("focused"))), ("frames", dict(body["frames"], extra=stamp("x"))),
        ):
            with self.subTest(key=key, wrong=wrong), self.assertRaises(Failed):
                validate_reading(raw(dict(body, **{key: wrong})), RUN, NONCE, 301, [])

    def test_count_and_display_are_measured_from_their_own_fixed_event(self):
        body = reading_fixture()
        down = next(t["down_ns"] for t in body["touches"] if t["event"] == "count")
        end = down + 15_000_000_000
        exact = dict(body, count_end_ns=end, count_shown_ns=end + 12_000_000_000)
        validate_reading(raw(exact), RUN, NONCE, 301, [])
        early = dict(exact, due_ms=2_090_000, stop_end_ns=2_091_000_000_000, stop_shown_ns=2_093_000_000_000)
        with self.assertRaises(Failed):
            validate_reading(raw(early), RUN, NONCE, 301, [])
        for k, value in (("count_end_ns", end + 1), ("count_end_ns", down - 1),
                         ("count_shown_ns", end - 1), ("count_shown_ns", end + 12_000_000_001)):
            with self.subTest(key=k, value=value), self.assertRaises(Failed):
                validate_reading(raw(dict(exact, **{k: value})), RUN, NONCE, 301, [])

    def test_reordered_overlapping_and_compressed_input(self):
        for index, change in ((1, dict(event="ask-repeat")), (2, dict(down_ns=602_100_000_000)),
                              (6, dict(up_ns=0)), (8, dict(down_ns=1)),
                              (19, dict(down_ns=750_000_000_000)), (-2, dict(down_ns=1_400_000_000_000))):
            with self.subTest(index=index), self.assertRaises(Failed):
                body = reading_fixture()
                body["touches"][index].update(change)
                validate_reading(raw(body), RUN, NONCE, 301, [])
        body = reading_fixture()
        for touch in body["touches"]:
            touch["down_ns"] //= 60
            touch["up_ns"] //= 60
        with self.assertRaises(Failed):
            validate_reading(raw(body), RUN, NONCE, 301, [])


if __name__ == "__main__":
    unittest.main()
