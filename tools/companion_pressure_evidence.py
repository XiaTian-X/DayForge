"""Cross-check the immutable identities and order of one 40-count page visit."""
from tools.companion_continuity_evidence import _fields, _integer, _uuid
from tools.run_command_process_gates import require


def validate_pressure(phase, record):
    _fields(record, "run nonce pid phase elapsed_ms cleaned journey")
    require(phase in ("add", "unknown") and record["phase"] == phase and record["cleaned"] is True
            and _integer(record["elapsed_ms"], 1) and record["elapsed_ms"] <= 1_500_000,
            "Unexpected repeated-count terminal")
    data = record["journey"]
    _fields(data, "total unknown check count asks writes checkOrder checkHeldMs checkReleasedMs elapsedMs poseSamples")
    require(type(data["total"]) is int and data["total"] == 40 and data["unknown"] is (phase == "unknown")
            and data["asks"] == [1, 10, 20, 30, 40] and all(type(i) is int for i in data["asks"])
            and isinstance(data["writes"], list) and len(data["writes"]) == 40, "Incomplete inputs or inquiries")
    check = data["check"]
    require(isinstance(check, list) and len(check) == 3 and all(_uuid(v) for v in check)
            and _uuid(data["count"]) and len({*check, data["count"]}) == 4,
            "Unidentified check or same counter")
    order, held, release, elapsed = (data[key] for key in ("checkOrder", "checkHeldMs", "checkReleasedMs", "elapsedMs"))
    require(all(_integer(v, 1) for v in (order, held, release, elapsed))
            and held < release <= elapsed <= record["elapsed_ms"], "Check outside visit")
    frames = data["poseSamples"]
    require(isinstance(frames, list) and len(frames) == 4
            and all(isinstance(f, list) and len(f) == 2 and _integer(f[0]) and _integer(f[1]) for f in frames)
            and held <= frames[0][0] < release <= frames[1][0] < frames[2][0] < frames[3][0] <= elapsed
            and frames[3][0] - frames[1][0] >= 850 and frames[0][1] > 0
            and all(frame[1] == 0 for frame in frames[1:]), "Missing waiting or post-answer pose samples")
    commands, facts, requests = set(), {check[1]}, {check[2]}
    previous_ms = frames[0][0]
    for n, row in enumerate(data["writes"], 1):
        require(isinstance(row, list) and len(row) == 7, "Malformed count evidence")
        index, gesture, command, fact, request, at, delivery = row
        require(type(index) is int and index == n and _integer(gesture, order + 1) and _integer(at, previous_ms + 1)
                and held <= at <= release, "Reordered count or early release")
        for value, seen in ((command, commands), (fact, facts), (request, requests)):
            require(_uuid(value) and value not in seen, "Missing or duplicated count identity")
            seen.add(value)
        expected = "FOLLOW_UP_PENDING" if phase == "unknown" and n == 40 else "CLOSED"
        require(delivery == expected, "Unexpected count delivery")
        order, previous_ms = gesture, at
