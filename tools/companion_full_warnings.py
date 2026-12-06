"""Read-only replay of the seven individual Gradle warning budgets in a companion full session."""

import argparse
import hashlib
import json
import re
import subprocess
import sys
from pathlib import Path

from tools import check_android_warnings as rules
from tools.check_android_profile_ledger import decode_json, require, valid_hash
from tools.run_android_tests import digest

ARCHIVE = Path("android/app/build/reports/dayforge-device")
BUDGET = Path("android/compiler-warning-budget.json")
CHECKER = Path("tools/check_android_warnings.py")
ERRORS = (
    OSError,
    ValueError,
    KeyError,
    TypeError,
    IndexError,
    subprocess.SubprocessError,
)


def _raw(path):
    require(
        path == path.resolve() and path.is_file(), f"Missing or linked evidence: {path}"
    )
    return path.read_bytes()


def _rules(repo, plan):
    commit = plan["source_commit"]
    require(re.fullmatch(r"[0-9a-f]{40}", commit), "Invalid source freeze")
    pins = {}
    for name, actual in (
        (BUDGET, repo / BUDGET),
        (CHECKER, Path(rules.__file__).resolve()),
    ):
        tree = subprocess.check_output(
            ["git", "-C", repo, "rev-parse", f"{commit}:{name.parts[0]}"], timeout=15
        )
        require(
            tree.decode().strip() == plan["source_trees"][name.parts[0]],
            "Warning source tree mismatch",
        )
        original = subprocess.check_output(
            ["git", "-C", repo, "show", f"{commit}:{name}"], timeout=15
        )
        require(
            _raw(actual) == original,
            f"Warning rule differs from session freeze: {name}",
        )
        pins[str(name)] = hashlib.sha256(original).hexdigest()
    return rules.load_budget(repo / BUDGET), pins


def _source(name, root, area, log, proof, plan, legacy_pin):
    """Return the originally captured stdout digest and command exit, never an XML verdict."""
    if name == "ordinary-build":
        expected = proof.get("ordinary_build_log_sha256") or legacy_pin
        require(
            valid_hash(expected) and (legacy_pin is None or legacy_pin == expected),
            "Missing or contradictory original ordinary build log digest",
        )
        # The plan is published only after Gradle and its initial warning check return successfully.
        return expected, 0
    if name.startswith("worker-"):
        require(
            proof["run_id"] == area.name
            and proof["session_id"] == plan["session_id"]
            and proof["android_tree"] == plan["android_tree"],
            "Wrong Worker session or source",
        )
        code = proof["exit_code"] if name == "worker-connected" else 0
        return proof["artifacts_sha256"][log], code
    require(
        proof["run_id"] == root.name
        and proof["apk_sha256"] == plan["ordinary_apk_sha256"],
        "Wrong ordinary session or APKs",
    )
    if name == "coverage":
        require(proof["log"]["path"] == log, "Wrong coverage invocation log")
        return proof["log"]["sha256"], proof["exit_code"]
    require(
        proof["shard_index"] == int(name[-1])
        and proof["session_id"] == plan["session_id"]
        and proof["android_tree"] == plan["android_tree"]
        and proof["raw_sha256"][log] == proof["gradle_log_sha256"],
        "Wrong ordinary shard, source or log",
    )
    return proof["gradle_log_sha256"], proof["gradle_exit_code"]


def audit(root, *, legacy_build_sha256=None):
    root = Path(root)
    repo = root.parents[len(ARCHIVE.parts)]
    require(
        root == repo / ARCHIVE / root.name
        and root == root.resolve()
        and re.fullmatch(r"[0-9a-f]{32}", root.name),
        "Expected an original companion session directory",
    )
    plan_path = root / "special-plan.json"
    plan = decode_json(_raw(plan_path))
    initial = decode_json(_raw(root / "session.json"))
    require(
        all(plan[k] == v for k, v in initial.items())
        and initial["session_id"] == plan["session_id"]
        and initial["source_commit"] == plan["source_commit"],
        "Changed initial session/plan",
    )
    budget, pins = _rules(repo, plan)
    worker = Path(plan["worker_checkout"]) / ARCHIVE / plan["worker_run_id"]
    require(
        re.fullmatch(r"[0-9a-f]{32}", worker.name)
        and worker.resolve() == worker
        and worker != root,
        "Invalid Worker archive",
    )
    invocations = [
        ("ordinary-build", root, "build.log", "special-plan.json"),
        ("worker-build", worker, "build.log", "c25.json"),
        ("worker-connected", worker, "connected.log", "c25.json"),
        *[
            (f"shard-{i}", root, f"shard-{i}.log", f"shard-{i}-capture.json")
            for i in range(3)
        ],
        (
            "coverage",
            root,
            "companion-full-coverage.log",
            "companion-full-coverage.json",
        ),
    ]
    rows = []
    for name, area, log, receipt in invocations:
        row = {
            "invocation": name,
            "run_id": area.name,
            "log": log,
            "receipt": receipt,
            "status": "UNPROVEN",
        }
        rows.append(row)
        try:
            original = _raw(area / receipt)
            row["receipt_sha256"] = hashlib.sha256(original).hexdigest()
            expected, code = _source(
                name, root, area, log, decode_json(original), plan, legacy_build_sha256
            )
            raw = _raw(area / log)
            row["log_sha256"] = hashlib.sha256(raw).hexdigest()
            require(
                valid_hash(expected) and row["log_sha256"] == expected,
                "Changed original Gradle log",
            )
            lines = raw.decode(errors="replace").splitlines()
            if name == "ordinary-build":
                compiler = _raw(root / "compiler.log")
                row["compiler_log_sha256"] = hashlib.sha256(compiler).hexdigest()
                require(
                    lines
                    and compiler.decode(errors="replace").splitlines()[-len(lines) :]
                    == lines,
                    "Build differs from the original warning log",
                )
            terminals = [
                line
                for line in lines
                if re.match(r"^BUILD (?:SUCCESSFUL|FAILED)\b", line)
            ]
            require(
                type(code) is int
                and len(terminals) == 1
                and terminals[0].startswith(
                    "BUILD SUCCESSFUL" if code == 0 else "BUILD FAILED"
                ),
                "Missing or inconsistent original Gradle exit/terminal",
            )
            observed = rules.parse_warnings(lines)
            growth = rules.find_growth(observed, budget)
            row.update(
                exit_code=code,
                terminal=terminals[0],
                warning_count=sum(observed.values()),
                growth=[
                    {"kind": kind, "message": msg, "observed": n, "allowed": limit}
                    for (kind, msg), n, limit in growth
                ],
                status="OVER_BUDGET" if growth else "WITHIN_BUDGET",
            )
        except ERRORS as error:
            row["error"] = str(error)
    return {
        "format": 1,
        "scope": "individual_gradle_warning_budgets",
        "run_id": root.name,
        "session_id": plan["session_id"],
        "source_commit": plan["source_commit"],
        "plan_sha256": digest(plan_path),
        "frozen_rules_sha256": pins,
        "invocations": rows,
        "passed": all(row["status"] == "WITHIN_BUDGET" for row in rows),
    }


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "run", type=Path, help="Original ordinary companion report directory"
    )
    parser.add_argument(
        "--legacy-build-sha256",
        help="Independently archived ordinary build digest for older plans",
    )
    args = parser.parse_args(argv)
    try:
        report = audit(args.run.resolve(), legacy_build_sha256=args.legacy_build_sha256)
        print(json.dumps(report, sort_keys=True, indent=2, ensure_ascii=False))
        return 0 if report["passed"] else 1
    except ERRORS as error:
        print(f"Warning budget unverified: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
