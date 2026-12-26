"""Offline P4 receipt checks. The host independently witnesses PID, time, images and termination."""
import hashlib
import json
import re

from tools.run_command_process_gates import require


CONTINUITY_PHASES = ("check", "running", "paused", "settled", "confirmed", "restored")
READING_FRAMES = ("idle", "focus", "motion", "replied", "filtered", "goals", "returned", "middle",
                  "paused", "resumed", "end", "stopped")
_COMMANDS = ["start", "pause", "resume", "stop"]
_QUESTIONS = ["start", "repeat", "motion", "filtered", "goals", "middle", "paused", "resumed", "end"]
_TOUCHES = (
    "start", "ask-start", "ask-repeat", "close-start", "ask-motion", "close-motion",
    "filter", "open-filtered", "ask-filtered", "close-filtered", "hide-filtered",
    "goals", "open-goals", "ask-goals", "close-goals", "hide-goals", "home", "unfilter", "count",
    "ask-middle", "pause", "ask-paused", "close-paused", "resume", "ask-resumed", "close-resumed",
    "ask-end", "close-end",
)
_TARGET_MS = 1_500_000
_NS_PER_MS = 1_000_000


def _uuid(value):
    return isinstance(value, str) and re.fullmatch(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}", value)


def _digest(value):
    return isinstance(value, str) and re.fullmatch("[0-9a-f]{64}", value)


def _integer(value, minimum=0):
    return type(value) is int and minimum <= value < 2**63


def _unique(pairs):
    result = dict(pairs)
    require(len(result) == len(pairs), "Duplicate P4 receipt key")
    return result


def _fields(data, names):
    require(isinstance(data, dict) and set(data) == set(names.split()), "Missing or unexpected P4 fields")


def _receipt(raw, run, nonce, pid, fields):
    require(isinstance(raw, bytes), "Missing P4 receipt bytes")
    try:
        step = json.loads(raw.decode("utf-8"), object_pairs_hook=_unique)
    except (ValueError, RecursionError):
        require(False, "Malformed P4 receipt")
    _fields(step, "run nonce pid " + fields)
    require(_uuid(run) and _uuid(nonce) and run != nonce and step["run"] == run and step["nonce"] == nonce
            and _integer(pid, 1) and _integer(step["pid"], 1) and step["pid"] == pid,
            "Wrong P4 run, nonce or live process")
    return step


def _state(data, index, *, cold):
    _fields(data, "queue facts timer selection wear mode actor session commands state goal millis allocated album")
    require(all(_digest(data[key]) for key in ("queue", "facts", "timer", "selection")), "Missing state witness")
    actor = (None, "CAT", "CAT", "CAT", "PANDA", "PANDA")[index]
    require(data["actor"] == actor and data["mode"] == ("FULL" if actor else "OFF")
            and (_digest(data["wear"]) if actor else data["wear"] is None), "Wrong selection or dressing")
    # The original Check and Confirm processes deliberately do not open the awarded album.
    album = ["TIMER", "CHECK"] if index >= 4 else ["CHECK"]
    if not cold and index in (0, 4):
        album = None
    require(data["album"] == album, "Missing, premature or reordered award")
    count = (0, 1, 2, 4, 4, 4)[index]
    require(data["commands"] == _COMMANDS[:count] and (_uuid(data["session"]) if count else data["session"] is None)
            and data["state"] == {0: "none", 1: "running", 2: "paused", 4: "stopped"}[count]
            and data["goal"] == ("none" if index < 3 else "pending" if index == 3 else "resolved"),
            "Wrong timer phase, command sequence or confirmation")
    active = data["millis"]
    bounds = {0: (0, 0), 1: (0, 0), 2: (1, 179_999), 4: (60_000, 180_000)}
    minimum, maximum = bounds[count]
    require(_integer(active) and minimum <= active <= maximum and _integer(data["allocated"])
            and data["allocated"] == (active if count == 4 else 0), "Wrong active time or allocation")


def validate_continuity(raw: bytes, run, nonce, pid, previous):
    step = _receipt(raw, run, nonce, pid, "phase prior_pids previous_sha256 identity check_fact before after")
    i = len(previous)
    require(i < len(CONTINUITY_PHASES) and step["phase"] == CONTINUITY_PHASES[i], "Unexpected recovery phase")
    pids = [item["pid"] for item, _ in previous]
    require(all(item["run"] == run and item["nonce"] == nonce and item["phase"] == CONTINUITY_PHASES[j]
                and _digest(digest) for j, (item, digest) in enumerate(previous))
            and step["prior_pids"] == pids and all(_integer(p, 1) for p in step["prior_pids"])
            and len(set(pids + [pid])) == i + 1
            and step["previous_sha256"] == (previous[-1][1] if previous else None), "Broken recovery chain")
    after = step["after"]
    _state(after, i, cold=False)
    require(_digest(step["identity"]) and _uuid(step["check_fact"]) and step["check_fact"] != after["session"],
            "Missing original owner or check-in identity")
    before = step["before"]
    if not previous:
        require(before is None, "Unexpected initial state")
    else:
        prior = previous[-1][0]
        _state(before, i - 1, cold=True)
        require(step["identity"] == prior["identity"] and step["check_fact"] == prior["check_fact"]
                and dict(before, album=prior["after"]["album"]) == prior["after"],
                "Cold read changed owner, fact, timer, queue or selection")
        require(after["facts"] == before["facts"] and
                (i == 1 or (after["session"] == before["session"] and after["wear"] == before["wear"])),
                "Original check-in, timer or leaf changed")
        # New commands extend immutable origins. Confirmation changes the queue but never rewrites the timer.
        for key, changed in (("timer", i <= 3), ("queue", i <= 4), ("selection", i in (1, 4))):
            if changed:
                require(all(after[key] != item["after"][key] for item, _ in previous), f"Stale {key} witness")
            else:
                require(after[key] == before[key], f"Unexpected {key} change")
        if i == 3:
            require(after["millis"] > before["millis"], "Resume added no active time")
        if i >= 4:
            require(after["millis"] == before["millis"], "Already settled duration changed")
        if i == 5:
            require(before == after, "Final cold read mutated state")
    return step, hashlib.sha256(raw).hexdigest()


def _reading_times(step):
    segments = step["segments_ms"]
    paused = step["paused_ms"]
    elapsed = step["elapsed_ms"]
    require(isinstance(segments, list) and len(segments) == 2 and all(_integer(n, 1) for n in segments)
            and 735_000 <= segments[0] <= 805_000 and sum(segments) == _TARGET_MS
            and _integer(paused, 1) and _integer(elapsed) and elapsed >= _TARGET_MS + paused
            and _integer(step["background_ms"], 2_000) and step["background_ms"] < segments[1]
            and all(_integer(step[k]) and step[k] == _TARGET_MS for k in ("active_ms", "allocated_ms")),
            "Reading session did not complete two active segments and an independent pause")
    samples = step["samples"]
    require(isinstance(samples, list) and all(_integer(t, 1) and t < _TARGET_MS for t in samples)
            and all(a < b for a, b in zip(samples, samples[1:])), "Invalid active time samples")
    # The fixture samples every minute. Require coverage of both halves, allowing a missed minute boundary.
    resumed = [t for t in samples if t > segments[0]]
    require(all(any(start <= t < start + 120_000 for t in samples) for start in range(0, 1_440_000, 120_000))
            and samples[-1] >= 1_440_000 and sum(t < segments[0] for t in samples) >= 3
            and len(resumed) >= 3 and resumed[1] - resumed[0] >= step["background_ms"],
            "Incomplete 25-minute observation or background return")
    require(_integer(step["motion_pixels"], 1) and _integer(step["motion_at_ms"], 70_000)
            and step["motion_at_ms"] <= samples[0] and _integer(step["motion_to_touch_ns"])
            and _integer(step["motion_still_to_touch_ns"])
            and step["motion_to_touch_ns"] < step["motion_still_to_touch_ns"] <= 440_000_000, "Missing interruption during spontaneous motion")


def _reading_touches(step):
    touches = step["touches"]
    require(isinstance(touches, list) and len(touches) == len(_TOUCHES), "Incomplete touch trace")
    down = {}
    last = 0
    for index, (event, touch) in enumerate(zip(_TOUCHES, touches)):
        _fields(touch, "event down_ns up_ns")
        begin, end = touch["down_ns"], touch["up_ns"]
        require(touch["event"] == event and _integer(begin, 1) and _integer(end, 1)
                and last < begin < end, "Missing, reordered or overlapping touch")
        if index and _TOUCHES[index - 1].startswith("ask-"):
            # Each question keeps its own response visible for 1.2s before the next gesture.
            require(begin - last >= 1_199 * _NS_PER_MS, "Question acknowledgement cut short")
        down[event] = begin
        last = end
    # Match elapsedRealtimeNanos against millisecond anchors, permitting clock truncation.
    ms = _NS_PER_MS
    commit, shown = step["count_end_ns"], step["count_shown_ns"]
    require(_integer(commit, 1) and _integer(shown, 1)
            and 0 <= commit - down["count"] <= 15_000 * ms
            and 0 <= shown - commit <= 12_000 * ms and shown < down["ask-middle"],
            "No timely count commit, acknowledgement or timer control after the count")
    due, end, completed = step["due_ms"], step["stop_end_ns"], step["stop_shown_ns"]
    require(_integer(due, 1) and _integer(end, 1) and _integer(completed, 1)
            and 0 <= due - step["segments_ms"][1] - down["resume"] // ms <= 15_000
            and last < due * ms and 0 <= end // ms - due <= 15_000
            and 0 <= completed - end <= 12_000 * ms, "Missing timely automatic stop and completed card")
    detected = down["ask-motion"] - step["motion_to_touch_ns"]
    require(detected - down["close-start"] >= 75_000 * ms
            and down["ask-motion"] - down["close-start"] < 76_080 * ms
            and detected - down["close-start"] >= (step["motion_at_ms"] - 1) * ms
            and down["ask-motion"] - down["start"] <= (step["samples"][0] + 1 + 15_000) * ms,
            "Motion touch outside the observed quiet period")
    require(down["ask-middle"] - down["start"] >= (735_000 - 1) * ms
            and down["ask-end"] - down["start"] >= (1_440_000 + step["paused_ms"] - 2) * ms
            and last - down["start"] <= (step["elapsed_ms"] + 1) * ms,
            "Question timeline inconsistent with actual reading")
    # The device requires each transition to commit within 15s of its original input.
    for earlier, later, duration in (("start", "pause", step["segments_ms"][0]),
                                     ("pause", "resume", step["paused_ms"])):
        require(abs(down[later] - down[earlier] - duration * ms) <= 15_001 * ms,
                "Timer segments inconsistent with touch times")


def validate_reading(raw: bytes, run, nonce, pid, previous):
    require(not previous, "Long reading is a single independent process")
    step = _receipt(raw, run, nonce, pid,
                    "session commands command_ids segments_ms paused_ms active_ms allocated_ms elapsed_ms "
                    "stop due_ms stop_end_ns stop_shown_ns count_facts count_outbox count_command count_fact count_request count_end_ns count_shown_ns actor temperament "
                    "questions frames samples touches motion_at_ms motion_pixels motion_to_touch_ns motion_still_to_touch_ns background_ms")
    require(step["actor"] == "CAT" and step["temperament"] == "CALM" and step["questions"] == _QUESTIONS,
            "Wrong cast or interaction sequence")
    commands = step["command_ids"]
    require(step["commands"] == _COMMANDS and step["stop"] == "AUTOMATIC"
            and isinstance(commands, list) and len(commands) == 4
            and all(_integer(step[k]) and step[k] == 1 for k in ("count_facts", "count_outbox")),
            "Unexpected timer commands, terminal or count outcome")
    ids = commands + [step[k] for k in ("session", "count_command", "count_fact", "count_request")]
    require(all(_uuid(v) for v in ids) and len(set(ids)) == len(ids), "Missing or reused business identifier")
    frames = step["frames"]
    _fields(frames, " ".join(READING_FRAMES))
    require(all(_digest(value) for value in frames.values()), "Missing frame digest")
    # Stable focused frames may be identical. Distinct poses must not reuse the same image.
    resting = {frames[k] for k in ("idle", "paused", "stopped")}
    focused = {frames[k] for k in ("focus", "replied", "filtered", "goals", "returned", "middle", "resumed", "end")}
    require(frames["paused"] != frames["idle"] and focused.isdisjoint(resting)
            and frames["motion"] not in resting | focused, "Reused motion or incompatible pose")
    _reading_times(step)
    _reading_touches(step)
    return step, hashlib.sha256(raw).hexdigest()
