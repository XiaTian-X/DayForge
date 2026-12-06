"""Run the approved three covered Mi 6 shards and the ordered real-Worker class.

Each session has its own original discoveries, raw results, APKs and terminal
report. --resume reopens that session under the same exclusive device lock.
"""

import argparse
import copy
import json
import os
import re
import signal
import subprocess
import sys
import time
import uuid
from pathlib import Path

from tools.android_joint_backend import backend_for_cases
from tools.companion_full_shards import BUDGETS
from tools.run_android_tests import (
    COMPONENT,
    COVERAGE_INPUT,
    COVERAGE_REPORT,
    RESULTS,
    TARGET,
    TEST_PACKAGE,
    Gate,
    check_global_arguments,
    digest,
    discover,
    verification_lock,
)
from tools.run_command_process_gates import require, save

SHARD_SECONDS = list(BUDGETS)
BUILD_TASKS = [
    "lintDebug",
    "assembleDebug",
    "assembleDeviceTest",
    "assembleDeviceTestAndroidTest",
]
# Both builds, discoveries, C25, coverage, backend startup and cleanup are additional to shard time.
SESSION_SECONDS = sum(SHARD_SECONDS) + 2 * 3600 + 2700 + 1800


def git(repo, *args):
    return subprocess.check_output(
        ["git", "-C", repo, *args], text=True, timeout=45
    ).strip()


def source(repo):
    require(
        not git(
            repo,
            "status",
            "--porcelain",
            "--",
            "android",
            "backend",
            "contracts",
            "docs/designs/examples",
            "tools",
        ),
        "A clean frozen checkout is required",
    )
    return {
        name: git(repo, "rev-parse", "HEAD:" + name)
        for name in (
            "android",
            "backend",
            "contracts",
            "docs/designs/examples",
            "tools",
        )
    }


def read_json(path):
    require(
        path.is_file() and not path.is_symlink(),
        f"Missing or linked evidence: {path.name}",
    )
    return json.loads(path.read_text())


def planned_partitions(repo, reference):
    require(re.fullmatch(r"[0-9a-f]{32}", reference), "Invalid Mi 6 planning reference")
    base = repo / "android/app/build/reports/dayforge-device" / reference
    identity = base / "identities.json"
    meta = read_json(base / "discovery-only.json")
    estimate = read_json(base / "shard-planning.json")
    require(
        meta["scope"] == "ordinary_log_only_planning"
        and meta["tests_executed"] == 0
        and meta["cleanup_completed"]
        and estimate["identities_sha256"]
        == meta["identities_sha256"]
        == digest(identity),
        "Planning inventory has no matching physical discovery",
    )
    data = read_json(identity)
    whole = {tuple(item) for item in data["whole_suite"]}
    shards = {
        int(key): {tuple(item) for item in items}
        for key, items in data["shards"].items()
    }
    require(
        whole
        and set(shards) == {0, 1, 2}
        and set.union(*shards.values()) == whole
        and sum(map(len, shards.values())) == len(whole),
        "Invalid planning partition",
    )
    for i, capacity in enumerate(SHARD_SECONDS):
        forecast = estimate["shards"][str(i)]["documented_and_recent"]
        seconds = forecast.get("seconds_ceil")
        minutes = forecast.get("minutes_ceil")
        require(
            type(seconds) is int
            and 0 < seconds <= capacity
            and type(minutes) is int
            and minutes == (seconds + 59) // 60,
            f"Invalid estimate or exceeded approved shard capacity for partition {i}",
        )
    return (
        whole,
        shards,
        {
            "run": reference,
            "identities_sha256": digest(identity),
            "budget_sha256": digest(base / "shard-planning.json"),
        },
    )


def device(gate):
    requested = os.environ.get("ANDROID_SERIAL", "")
    require(requested, "An explicit authorized Mi 6 serial is required")
    output = gate.execute(
        "physical-" + uuid.uuid4().hex,
        [sys.executable, "-B", str(gate.repo / "tools/check_android_device.py")],
        30,
    )
    gate.serial = output.read_text().strip()
    require(
        gate.serial == requested,
        "The requested serial must match the authorized physical device",
    )
    for prop, allowed in [
        ("ro.product.model", "MI 6"),
        ("ro.kernel.qemu", None),
        ("ro.boot.qemu", None),
    ]:
        log = gate.adb_command("device-" + uuid.uuid4().hex, "shell", "getprop", prop)
        value = log.read_text().strip()
        require(
            value == allowed if allowed is not None else value != "1",
            "A physical Mi 6 is required",
        )
    gate.owned_device = True


def clean(gate, prefix):
    gate.cleanup(prefix)
    for package in (TARGET, TEST_PACKAGE):
        out = gate.adb_command(
            prefix + "-absent-" + package, "shell", "pm", "list", "packages", package
        )
        require(
            not out.read_text().strip(), "An isolated package remained after cleanup"
        )


def preflight(gate, worker, reference, trees):
    from tools.companion_full_shards import archive_ordinary_apks, discover_ordinary

    wanted, prior_shards, ref = planned_partitions(gate.repo, reference)
    session = str(uuid.uuid4())
    plan = {
        "format": 1,
        "session_id": session,
        "source_commit": git(gate.repo, "rev-parse", "HEAD"),
        "source_trees": trees,
        "android_tree": trees["android"],
        "serial": gate.serial,
        "shard_seconds": SHARD_SECONDS,
        "ordinary_method_ms": 150000,
        "worker_run_id": worker.run.name,
        "worker_checkout": str(worker.repo),
        "budget_reference": ref,
        "session_seconds": SESSION_SECONDS,
        "started_unix": time.time(),
    }
    save(gate.run / "session.json", plan)
    print("Building and sealing both ordinary supply APKs", flush=True)
    gate.execute(
        "build", ["./gradlew", "--no-daemon", *BUILD_TASKS], gate.build_timeout_seconds
    )
    gate.check_warnings()
    plan["ordinary_build_log_sha256"] = digest(gate.run / "build.log")
    pins = archive_ordinary_apks(gate)
    plan["ordinary_apk_sha256"] = pins
    for path, label in (
        (RESULTS, "results"),
        (COVERAGE_INPUT, "coverage-input"),
        (COVERAGE_REPORT, "coverage-report"),
    ):
        gate.rotate(path, "preexisting-" + label)
    clean(gate, "initial")
    for index, apk in enumerate(gate.apks()):
        gate.adb_command("ordinary-install-" + str(index), "install", "-r", str(apk))
    full = gate.adb_command(
        "discovery",
        "shell",
        "am",
        "instrument",
        "-w",
        "-r",
        "-e",
        "log",
        "true",
        "-e",
        "timeout_msec",
        "150000",
        COMPONENT,
        timeout=180,
    )
    whole = discover(full.read_text())
    parts = gate.discover_shards(whole)
    require(
        wanted == whole and all(parts[i][0] == prior_shards[i] for i in range(3)),
        "Fresh discoveries differ from the approved identity/budget inventory",
    )
    ordinary = discover_ordinary(gate, parts, pins)
    require(
        [digest(p) for p in gate.apks()] == pins,
        "Ordinary APK changed during discovery",
    )
    plan["discovery_sha256"] = {
        p.name: digest(p) for p in [full, *(parts[i][1] for i in range(3))]
    }
    plan["ordinary_discovery_sha256"] = {
        ordinary[i][1].name: digest(ordinary[i][1]) for i in range(3)
    }
    clean(gate, "after-discovery")
    save(gate.run / "special-plan.json", plan)
    print(
        f"Frozen {len(whole)} identities. Ordinary after C25 routing: {[len(ordinary[i][0]) for i in range(3)]}",
        flush=True,
    )
    return plan, whole, parts, ordinary


def reopen(gate, worker, trees, reference):
    plan = read_json(gate.run / "special-plan.json")
    wanted, planned, ref = planned_partitions(gate.repo, reference)
    require(
        plan["source_trees"] == trees
        and plan["serial"] == gate.serial
        and plan["budget_reference"] == ref
        and plan["worker_run_id"] == worker.run.name
        and plan["worker_checkout"] == str(worker.repo)
        and plan["shard_seconds"] == SHARD_SECONDS,
        "Cannot resume a different source, device, budget or profile",
    )
    for name, pin in {
        **plan["discovery_sha256"],
        **plan["ordinary_discovery_sha256"],
    }.items():
        require(
            name == Path(name).name and digest(gate.run / name) == pin,
            "Discovery changed since the freeze",
        )
    full = discover((gate.run / "discovery.log").read_text())
    parts = {
        i: (discover((p := gate.run / f"partition-{i}.log").read_text()), p)
        for i in range(3)
    }
    require(
        full == wanted and all(parts[i][0] == planned[i] for i in range(3)),
        "Resumed discovery mismatch",
    )
    ordinary = {}
    for name in plan["ordinary_discovery_sha256"]:
        path = gate.run / name
        found = discover(path.read_text())
        matches = [
            i
            for i in range(3)
            if found
            == {
                case
                for case in parts[i][0]
                if case[0] != "com.dayforge.widget.RealWidgetRefreshLifecycleTest"
            }
        ]
        require(
            len(matches) == 1 and matches[0] not in ordinary,
            "Ordinary profile partition mismatch",
        )
        ordinary[matches[0]] = (found, path)
    require(set(ordinary) == {0, 1, 2}, "Three ordinary discoveries required")
    require(
        [digest(p) for p in gate.apks()] == plan["ordinary_apk_sha256"],
        "Resumed ordinary APK mismatch",
    )
    return plan, full, parts, ordinary


def state(gate, phase, **detail):
    status = {
        "phase": phase,
        "observed_unix": time.time(),
        "host_pid": os.getpid(),
        **detail,
    }
    save(gate.run / "activity.json", status)
    print(f"{time.strftime('%F %T')} {phase}", detail, flush=True)


def has_receipt(gate, index):
    return (gate.run / f"shard-{index}-capture.json").is_file()


def run_shards(gate, plan, ordinary):
    from tools.companion_full_recovery import (
        recover_unsealed_shard,
        verify_sealed_shard_backend,
    )
    from tools.companion_full_shards import run_ordinary_shard

    receipts = []
    for index in range(3):
        state(
            gate,
            "ordinary-shard",
            index=index,
            cases=len(ordinary[index][0]),
            seconds=SHARD_SECONDS[index],
        )
        pins = plan["ordinary_apk_sha256"]
        if has_receipt(gate, index):
            verify_sealed_shard_backend(gate, index)
            receipts.append(run_ordinary_shard(gate, index, ordinary, pins, []))
            continue
        fixture = copy.copy(gate)
        fixture.run = gate.run / f"shard-{index}-backend"
        fixture.config_phase_results = gate.run / f"shard-{index}-results"
        if fixture.run.exists():
            # An interrupted attempt remains auditable. An unfinished native
            # instrumentation must be settled before moving the shared device.
            receipts.append(recover_unsealed_shard(gate, index))
            continue
        fixture.run.mkdir(exist_ok=False)
        fixture.logs, fixture.evidence = [], {}
        try:
            with backend_for_cases(fixture, ordinary[index][0]) as arguments:
                receipt = run_ordinary_shard(gate, index, ordinary, pins, arguments)
            save(
                fixture.run / "backend-capture.json",
                {"completed": True, "proof": fixture.evidence},
            )
            receipts.append(receipt)
            if receipt["status"] == "incomplete":
                clean(
                    gate,
                    "after-incomplete-shard-" + str(index) + "-" + uuid.uuid4().hex,
                )
        except (
            OSError,
            ValueError,
            RuntimeError,
            KeyError,
            subprocess.SubprocessError,
        ) as error:
            save(
                fixture.run / "backend-error.json",
                {"error": str(error), "type": type(error).__name__},
            )
            # Only attempt another independent shard after positively verifying cleanup.
            clean(
                gate, "after-interrupted-shard-" + str(index) + "-" + uuid.uuid4().hex
            )
            state(gate, "shard-failed", index=index, error=str(error))
            receipts.append(
                read_json(gate.run / f"shard-{index}-capture.json")
                if has_receipt(gate, index)
                else {
                    "index": index,
                    "status": "infrastructure_error",
                    "error": str(error),
                }
            )
    return receipts


def perform(gate, worker, trees, reference, resuming):
    from tools.companion_full_recovery import RecoveryUnsafe, final_cleanup
    from tools.companion_full_results import calibrate, finalize
    from tools.companion_full_worker import run_worker, validate_worker

    if resuming:
        plan, full, parts, ordinary = reopen(gate, worker, trees, reference)
    else:
        plan, full, parts, ordinary = preflight(gate, worker, reference, trees)
    args = {
        "session_id": plan["session_id"],
        "android_tree": trees["android"],
        "partitions": {i: p[0] for i, p in parts.items()},
    }
    state(gate, "real-worker", directory=worker.run.name)
    replaying_partial_worker = (
        resuming
        and any(worker.run.iterdir())
        and not (worker.run / "c25.json").exists()
    )
    try:
        if (worker.run / "c25.json").exists():
            validate_worker(worker.run, **args)
        else:
            run_worker(worker, **args)
    except (
        OSError,
        ValueError,
        RuntimeError,
        KeyError,
        subprocess.SubprocessError,
    ) as error:
        if replaying_partial_worker:
            raise RecoveryUnsafe(
                "Original Worker attempt has no proven terminal or cleanup"
            ) from error
        save(
            gate.run / "worker-error.json",
            {"type": type(error).__name__, "error": str(error)},
        )
        clean(worker, "after-worker-error-" + uuid.uuid4().hex)
    receipts = run_shards(gate, plan, ordinary)
    state(gate, "coverage")
    coverage_file = gate.run / "companion-full-coverage.json"
    coverage = (
        read_json(coverage_file)
        if coverage_file.exists()
        else calibrate(gate, receipts, plan["ordinary_apk_sha256"])
    )
    final_cleanup(gate, clean)
    require(
        source(gate.repo) == trees and source(worker.repo) == trees,
        "Frozen inputs changed during the session",
    )
    summary = finalize(
        gate,
        session_id=plan["session_id"],
        android_tree=trees["android"],
        full_discovery=full,
        partitions=parts,
        ordinary_receipts=receipts,
        worker_run=worker.run,
        coverage=coverage,
        cleanup=True,
    )
    state(gate, "finished", passed=summary["passed"])
    return summary["passed"]


def main(argv=None):
    from tools.companion_full_recovery import RecoveryUnsafe

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--worker-checkout", type=Path, required=True)
    parser.add_argument(
        "--budget-reference",
        required=True,
        help="Physical log-only discovery with approved per-shard reservations",
    )
    parser.add_argument(
        "--resume",
        metavar="RUN_ID",
        help="Continue an existing, already prepared session",
    )
    opt = parser.parse_args(argv)
    repo = Path(__file__).resolve().parent.parent
    worker_repo = opt.worker_checkout.resolve(strict=True)
    require(
        worker_repo != repo,
        "C25 and ordinary builds need independent output directories",
    )
    trees = source(repo)
    require(
        source(worker_repo) == trees,
        "Ordinary and Worker checkouts must contain the same source",
    )
    check_global_arguments(repo)
    check_global_arguments(worker_repo)
    with verification_lock():
        gate = Gate(repo, existing_run_id=opt.resume)
        gate.capture_companion_owners = True
        prior = read_json(gate.run / "special-plan.json") if opt.resume else None
        worker = Gate(
            worker_repo, existing_run_id=prior["worker_run_id"] if prior else None
        )
        print(
            f"Special full Mi 6 run: {gate.run}\nReal Worker run: {worker.run}",
            flush=True,
        )

        def interrupt(signum, frame):
            raise KeyboardInterrupt(f"Physical session interrupted by signal {signum}")

        start = time.time() if prior is None else prior["started_unix"]
        remaining = int(start + SESSION_SECONDS - time.time())
        require(remaining > 0, "Predeclared complete session time has expired")
        for number in (signal.SIGTERM, signal.SIGALRM):
            signal.signal(number, interrupt)
        signal.alarm(remaining)
        try:
            device(gate)
            worker.serial = gate.serial
            passed = perform(
                gate, worker, trees, opt.budget_reference, bool(opt.resume)
            )
            return 0 if passed else 1
        except RecoveryUnsafe as err:
            state(gate, "prior-process-not-settled", error=str(err))
            raise
        except BaseException as err:
            state(gate, "interrupted", error=str(err), kind=type(err).__name__)
            if gate.owned_device:
                clean(gate, "interruption-" + uuid.uuid4().hex)
            raise
        finally:
            signal.alarm(0)


if __name__ == "__main__":
    raise SystemExit(main())
