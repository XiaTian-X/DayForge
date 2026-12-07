"""Run three covered physical-device shards and the ordered real-Worker class.

Each session has its own original discoveries, raw results, APKs and terminal
report. --resume reopens that session under the same exclusive device lock.
"""

import argparse
import copy
import json
import os
import re
import shutil
import signal
import subprocess
import sys
import time
import uuid
from pathlib import Path

from tools.android_joint_backend import backend_for_cases
from tools.companion_full_shards import BUDGETS, MI6_SERIAL, is_k60_serial, session_seconds, shard_budgets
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
SESSION_SECONDS = session_seconds(MI6_SERIAL)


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


def planned_partitions(repo, reference, serial=MI6_SERIAL):
    require(re.fullmatch(r"[0-9a-f]{32}", reference), "Invalid physical planning reference")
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
    if is_k60_serial(serial):
        hashes = meta.get("apk_sha256")
        require(isinstance(hashes, list) and len(hashes) == 2
                and all(isinstance(pin, str) and re.fullmatch("[0-9a-f]{64}", pin) for pin in hashes)
                and hashes == estimate.get("apk_sha256"),
                "K60 inventory and cost report must identify the same APKs")
        require(meta.get("serial") == estimate.get("serial") == serial
                and meta.get("model") == "23078RKD5C" and str(meta.get("api")) == "36"
                and meta.get("log_only") is True and meta.get("run") == reference,
                "K60 capacity requires its own physical discovery and timing evidence")
        for filename in ("discovery.log", *(f"partition-{i}.log" for i in range(3))):
            require(digest(base / filename) == meta["hashes"][filename], "Planning discovery log differs")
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
    if is_k60_serial(serial):
        require(discover((base / "discovery.log").read_text()) == whole and all(
            discover((base / f"partition-{i}.log").read_text()) == shards[i] for i in range(3)
        ), "K60 planning identities differ from the native discovery events")
    for i, capacity in enumerate(shard_budgets(serial)):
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
            **({"discovery_meta_sha256": digest(base / "discovery-only.json"),
                "apk_sha256": hashes} if is_k60_serial(serial) else {}),
        },
    )


def device(gate):
    requested = os.environ.get("ANDROID_SERIAL", "")
    shard_budgets(requested)  # Only the explicitly requested, approved device may be opened.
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
    identity = [("ro.product.model", "MI 6")]
    if is_k60_serial(requested):
        identity = [("ro.product.model", "23078RKD5C"), ("ro.product.device", "corot"),
                    ("ro.build.version.sdk", "36")]
    gate.physical_identity = {}
    for prop, allowed in [
        *identity,
        ("ro.kernel.qemu", None),
        ("ro.boot.qemu", None),
    ]:
        log = gate.adb_command("device-" + uuid.uuid4().hex, "shell", "getprop", prop)
        value = log.read_text().strip()
        if is_k60_serial(requested) and (prop, allowed) in identity:
            gate.physical_identity[prop] = {"log": log.name, "sha256": digest(log)}
        require(
            value == allowed if allowed is not None else value != "1",
            "Physical device properties differ from the approved session",
        )
    gate.owned_device = True


def check_k60_space(gate, worker, resuming):
    # A cold checkout produced 2.3 GiB of build outputs; retained ordinary runs
    # have exceeded 420 MiB. Reserve 3 GiB per cold profile on its real filesystem.
    gib = 1024**3
    ordinary = gib // 2 if resuming else 3 * gib
    real_worker = 0 if resuming and (worker.run / "c25.json").is_file() else 3 * gib
    volumes = {}
    for root, needed in ((gate.run, ordinary), (worker.run, real_worker)):
        volume = root.stat().st_dev
        free = shutil.disk_usage(root).free
        entry = volumes.setdefault(volume, {"required": 0, "free": free})
        entry["required"] += needed
        entry["free"] = min(entry["free"], free)
    save(gate.run / ("disk-preflight-" + uuid.uuid4().hex + ".json"), list(volumes.values()))
    for entry in volumes.values():
        require(entry["free"] >= entry["required"],
                f"Insufficient space for the declared full run: {entry['required']} bytes required, {entry['free']} available")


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

    wanted, prior_shards, ref = planned_partitions(gate.repo, reference, gate.serial)
    session = str(uuid.uuid4())
    plan = {
        "format": 1,
        "session_id": session,
        "source_commit": git(gate.repo, "rev-parse", "HEAD"),
        "source_trees": trees,
        "android_tree": trees["android"],
        "serial": gate.serial,
        **({"physical_identity": gate.physical_identity} if is_k60_serial(gate.serial) else {}),
        "shard_seconds": list(shard_budgets(gate.serial)),
        "ordinary_method_ms": 150000,
        "worker_run_id": worker.run.name,
        "worker_checkout": str(worker.repo),
        "budget_reference": ref,
        "session_seconds": session_seconds(gate.serial),
        "started_unix": gate.session_started if is_k60_serial(gate.serial) else time.time(),
    }
    save(gate.run / "session.json", plan)
    print("Building and sealing both ordinary supply APKs", flush=True)
    gate.execute(
        "build", ["./gradlew", "--no-daemon", *BUILD_TASKS], gate.build_timeout_seconds
    )
    gate.check_warnings()
    plan["ordinary_build_log_sha256"] = digest(gate.run / "build.log")
    pins = archive_ordinary_apks(gate)
    if is_k60_serial(gate.serial):
        require(pins == ref["apk_sha256"], "Built APKs differ from the K60 planning installation")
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
    wanted, planned, ref = planned_partitions(gate.repo, reference, gate.serial)
    require(
        plan["source_trees"] == trees
        and plan["serial"] == gate.serial
        and plan["budget_reference"] == ref
        and plan["worker_run_id"] == worker.run.name
        and plan["worker_checkout"] == str(worker.repo)
        and plan["shard_seconds"] == list(shard_budgets(gate.serial))
        and plan["session_seconds"] == session_seconds(gate.serial),
        "Cannot resume a different source, device, budget or profile",
    )
    if is_k60_serial(gate.serial):
        require(set(plan["physical_identity"]) == set(gate.physical_identity),
                "Missing original physical device identity")
        for prop, saved in plan["physical_identity"].items():
            name = saved["log"]
            old = gate.run / name
            current = gate.run / gate.physical_identity[prop]["log"]
            require(Path(name).name == name and digest(old) == saved["sha256"]
                    and old.read_bytes() == current.read_bytes(),
                    "Physical identity changed since the session started")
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
    from tools.companion_k60_permission import prepare_new_shard

    receipts = []
    for index in range(3):
        state(
            gate,
            "ordinary-shard",
            index=index,
            cases=len(ordinary[index][0]),
            seconds=plan["shard_seconds"][index],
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
        if is_k60_serial(gate.serial):
            prepare_new_shard(gate, index, plan)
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
    if is_k60_serial(gate.serial):
        args["expected_serial"] = gate.serial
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
            f"Physical full run: {gate.run}\nReal Worker run: {worker.run}",
            flush=True,
        )

        def interrupt(signum, frame):
            raise KeyboardInterrupt(f"Physical session interrupted by signal {signum}")

        start = time.time() if prior is None else prior["started_unix"]
        gate.session_started = start
        outer_seconds = session_seconds(gate.serial)
        if prior is not None:
            require(prior["serial"] == gate.serial and prior["session_seconds"] == outer_seconds,
                    "Cannot resume with another device or outer deadline")
        remaining = int(start + outer_seconds - time.time())
        require(remaining > 0, "Predeclared complete session time has expired")
        for number in (signal.SIGTERM, signal.SIGALRM):
            signal.signal(number, interrupt)
        signal.alarm(remaining)
        try:
            if is_k60_serial(gate.serial):
                check_k60_space(gate, worker, prior is not None)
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
