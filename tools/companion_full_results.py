"""Account for one physical three-shard + real Worker session. Never produces ordinary/P1 evidence."""

import hashlib
import codecs
import json
import os
import re
import shutil
import subprocess
import tempfile
import xml.etree.ElementTree as ET
from collections import Counter
from pathlib import Path

from tools import companion_full_warnings
from tools.android_joint_backend import (
    DIRECT_SENDER_PHASE_CLASS,
    CONFIG_PHASE_GROUPS,
    JOINT_ARGUMENT_NAMES,
    JOINT_CONFIG_PHASE_CLASS,
    JOINT_RECOVERY_CLASS,
    ORDINARY_JOINT_CLASSES,
    phase_members_shard,
    verify_config_worker_cursor,
)
from tools.check_android_coverage import validate as validate_coverage
from tools.check_android_profile_ledger import decode_json, valid_hash, xml_outcomes
from tools.companion_full_recovery import RecoveryUnsafe, validate_final_cleanup
from tools.companion_full_shards import is_k60_serial, session_seconds, shard_budgets, shard_scope
from tools.run_android_tests import (
    COVERAGE_INPUT,
    COVERAGE_REPORT,
    SHARDS,
    TARGET,
    TEST_PACKAGE,
    digest,
    discover,
)
from tools.run_command_process_gates import Failed

C25 = "com.dayforge.widget.RealWidgetRefreshLifecycleTest"
C25_METHODS = {
    (
        C25,
        "a_cancellationCannotReleaseHostOrAdmitNextOwnerUntilActualFinallyAndJobExit",
    ),
    (
        C25,
        "b_failedTestBodyStillDrainsItsActualQueuedWorkerAndPreservesOriginalFailure",
    ),
    (C25, "c_realQueuedSuccessCompletesEveryBodyAndJobBeforeHostCleanup"),
}
COVERAGE_COMMAND = [
    "./gradlew",
    "--no-daemon",
    "--no-build-cache",
    "createDeviceTestCoverageReport",
    "-x",
    "connectedDeviceTestAndroidTest",
]
EVIDENCE_ERRORS = (
    OSError,
    subprocess.SubprocessError,
    ValueError,
    KeyError,
    IndexError,
    TypeError,
    ET.ParseError,
    Failed,
    RecoveryUnsafe,
)


def require(condition, message):
    if not condition:
        raise ValueError(message)


def pin(root, path, *, allow_empty=False):
    relative = path.relative_to(root)
    require(
        relative.parts and ".." not in relative.parts and not root.is_symlink(),
        "Invalid evidence root/path",
    )
    cursor = root
    for part in relative.parts:
        cursor = cursor / part
        require(not cursor.is_symlink(), f"Linked evidence: {relative}")
    if allow_empty and path.is_file() and path.stat().st_size == 0:
        checksum = hashlib.sha256(b"").hexdigest()
    else:
        checksum = digest(path)
    return {"path": relative.as_posix(), "sha256": checksum}


def immutable_json(path, value):
    """Atomic publication; neither a retry nor an interrupted writer can replace a previous result."""
    data = (
        json.dumps(value, ensure_ascii=False, indent=2, sort_keys=True) + "\n"
    ).encode()
    with tempfile.NamedTemporaryFile(
        dir=path.parent, prefix=".pending-", delete=False
    ) as file:
        temporary = Path(file.name)
        file.write(data)
        file.flush()
        os.fsync(file.fileno())
    try:
        try:
            os.link(temporary, path)
        except FileExistsError:
            require(
                not path.is_symlink() and path.read_bytes() == data,
                f"Result already frozen: {path.name}",
            )
    finally:
        temporary.unlink(missing_ok=True)


def read_json(root, name):
    path = root / name
    pin(root, path)
    return decode_json(path.read_bytes())


def collection(root, directory, pattern):
    location = root / directory
    require(not location.is_symlink(), f"Linked artifact directory: {directory}")
    return {
        item["path"]: item["sha256"]
        for path in sorted(location.rglob(pattern))
        for item in [pin(root, path)]
    }


def ordinary_ec(root, index, apk_hashes):
    capture = read_json(root, f"shard-{index}-capture.json")
    session = read_json(root, "session.json")
    require(
        all(capture[k] == session[k] for k in ("session_id", "android_tree", "serial")),
        "EC session/source/device mismatch",
    )
    require(
        capture["run_id"] == root.name
        and type(capture["shard_index"]) is int
        and capture["shard_index"] == index
        and capture["apk_sha256"] == apk_hashes,
        f"Shard {index} EC belongs to another execution",
    )
    actual = collection(root, f"shard-{index}-coverage", "*.ec")
    require(
        len(actual) == 1 and actual == capture["coverage_sha256"],
        f"Shard {index} EC missing, extra or changed",
    )
    return actual


def calibrate(gate, ordinary_receipts, apk_sha256):
    """Run only AGP's existing host report task, even when those same three input runs contain red XML."""
    root = gate.run
    receipt_file = root / "companion-full-coverage.json"
    if receipt_file.exists():
        sealed = read_json(root, receipt_file.name)
        if sealed.get("passed") is True:
            try:
                verify_coverage(root, sealed, list(apk_sha256))
            except EVIDENCE_ERRORS as error:
                return {
                    **sealed,
                    "passed": False,
                    "issues": [f"Previously sealed calibration changed: {error}"],
                }
        return sealed
    result = {
        "format": 1,
        "run_id": root.name,
        "apk_sha256": list(apk_sha256),
        "command": COVERAGE_COMMAND,
        "exit_code": None,
        "passed": False,
        "inputs": [],
        "issues": [],
    }
    try:
        require(
            not (root / "companion-full-coverage.log").exists(),
            "Previously started calibration lacks its terminal receipt",
        )
        require(
            len(apk_sha256) == 2 and all(valid_hash(h) for h in apk_sha256),
            "Invalid ordinary APK hashes",
        )
        for index in range(SHARDS):
            mapping = ordinary_ec(root, index, list(apk_sha256))
            path, checksum = next(iter(mapping.items()))
            result["inputs"].append({"shard": index, "path": path, "sha256": checksum})
        require(
            [digest(p) for p in gate.apks()] == list(apk_sha256),
            "Ordinary APKs changed before report",
        )
        gate.rotate(COVERAGE_INPUT, "pre-calibration-coverage-input")
        gate.rotate(COVERAGE_REPORT, "pre-calibration-coverage-report")
        destination = gate.build / COVERAGE_INPUT
        destination.mkdir(parents=True, exist_ok=False)
        for item in result["inputs"]:
            path = destination / f"shard-{item['shard']}.ec"
            shutil.copyfile(root / item["path"], path)
            require(digest(path) == item["sha256"], "EC staging mismatch")
        try:
            gate.execute("companion-full-coverage", list(COVERAGE_COMMAND), 300)
            result["exit_code"] = 0
        finally:
            # Retain even an incomplete/invalid AGP product alongside its original input bytes.
            gate.rotate(COVERAGE_REPORT, "calibrated-coverage-report")
            gate.rotate(COVERAGE_INPUT, "calibrated-coverage-input")
        report = root / "calibrated-coverage-report/report.xml"
        result["report"] = pin(root, report)
        result["issues"].extend(validate_coverage(report))
        require(
            [digest(p) for p in gate.apks()] == list(apk_sha256),
            "Ordinary APKs changed during report",
        )
        result["log"] = pin(root, root / "companion-full-coverage.log")
        verify_coverage(root, result, list(apk_sha256))
        result["passed"] = not result["issues"]
    except EVIDENCE_ERRORS as error:
        result["issues"].append(str(error))
    log = root / "companion-full-coverage.log"
    if log.is_file() and not log.is_symlink():
        result["log"] = pin(root, log, allow_empty=True)
    immutable_json(root / "companion-full-coverage.json", result)
    return result


def verify_coverage(root, result, apk_hashes):
    require(
        result["run_id"] == root.name
        and result["apk_sha256"] == apk_hashes
        and result["command"] == COVERAGE_COMMAND
        and type(result["exit_code"]) is int
        and result["exit_code"] == 0,
        "Coverage execution unproven",
    )
    require(len(result["inputs"]) == SHARDS, "Three original shard ECs required")
    staged = {}
    for i, item in enumerate(result["inputs"]):
        require(
            item["shard"] == i
            and ordinary_ec(root, i, apk_hashes) == {item["path"]: item["sha256"]},
            f"Coverage input no longer matches original shard {i}",
        )
        staged[f"calibrated-coverage-input/shard-{i}.ec"] = item["sha256"]
    require(
        collection(root, "calibrated-coverage-input", "*.ec") == staged,
        "AGP staged EC set differs",
    )
    report = root / "calibrated-coverage-report/report.xml"
    require(pin(root, report) == result["report"], "Coverage report changed")
    require(
        not validate_coverage(report),
        "Coverage report fails original canary calibration",
    )
    log = root / "companion-full-coverage.log"
    require(pin(root, log) == result["log"], "Coverage Gradle output changed")
    text = log.read_text(errors="replace")
    require(
        re.search(r"(?m)^> Task :app:createDeviceTestCoverageReport\s*$", text)
        and re.search(r"(?m)^BUILD SUCCESSFUL\b", text),
        "Original AGP coverage task did not execute successfully",
    )


def read_xml(root, directory, unit):
    # Reuse the profile ledger's fail/error/skip handling and its independent read_cases check
    # for all-green suites. Keep raw file pins even when the XML itself cannot be trusted.
    pins = collection(root, directory, "TEST-*.xml")
    unit["original_xml_sha256"] = pins
    require(
        all(Path(p).parent == Path(directory) for p in pins),
        "Unexpected nested original TEST XML",
    )
    return xml_outcomes(root, [{"path": p, "sha256": h} for p, h in pins.items()])


def capture_cases(values):
    require(
        isinstance(values, list)
        and all(
            isinstance(x, list)
            and len(x) == 2
            and all(isinstance(v, str) and v for v in x)
            for x in values
        ),
        "Malformed capture case set",
    )
    pairs = [tuple(x) for x in values]
    require(len(pairs) == len(set(pairs)), "Duplicate capture case")
    return set(pairs)


def unit_rows(unit, expected, actual):
    unexpected = set(actual) - expected
    unit["cases"] = [
        {
            "class": cls,
            "method": method,
            **actual.get((cls, method), {"state": "NOT_REPORTED"}),
        }
        for cls, method in sorted(expected)
    ]
    unit["unexpected_cases"] = [
        {"class": cls, "method": method, **actual[cls, method]}
        for cls, method in sorted(unexpected)
    ]
    if unexpected:
        unit["issues"].append(f"{len(unexpected)} unexpected XML identities")
    missing = expected - set(actual)
    if missing:
        unit["issues"].append(f"{len(missing)} identities not reported")
    if any(case["state"] != "PASS" for case in actual.values()):
        unit["issues"].append("Original XML contains a failure, error or skipped test")


def archived_apks(root, plan):
    manifest = read_json(root, "ordinary-apks/manifest.json")
    require(
        manifest["run_id"] == root.name
        and all(manifest[k] == plan[k] for k in ("session_id", "android_tree")),
        "Wrong ordinary APK archive run/session/tree",
    )
    signers = set()
    for package, checksum in zip(
        (TARGET, TEST_PACKAGE), plan["ordinary_apk_sha256"], strict=True
    ):
        record = manifest["packages"][package]
        actual = pin(root, root / "ordinary-apks" / (package + ".apk"))
        require(
            record["path"] == actual["path"]
            and actual["sha256"] == record["sha256"] == checksum
            and valid_hash(record["certificate_sha256"]),
            "Frozen signed APK differs from plan",
        )
        signers.add(record["certificate_sha256"])
    require(len(signers) == 1, "Ordinary APK signer mismatch")
    return pin(root, root / "ordinary-apks/manifest.json")


def backend_proof(root, i, methods):
    directory = root / f"shard-{i}-backend"
    require(
        not (directory / "backend-error.json").exists(),
        "Original backend context failed",
    )
    capture = read_json(root, f"shard-{i}-backend/backend-capture.json")
    classes = {cls for cls, _ in methods}
    needs = {}
    if classes & ORDINARY_JOINT_CLASSES:
        needs["joint_backend"] = "joint-backend"
    if JOINT_RECOVERY_CLASS in classes:
        needs["recovery_backend"] = "recovery-backend"
    require(
        capture["completed"] is True and set(capture["proof"]) == set(needs),
        "Incomplete backend proof set",
    )
    pins = [pin(root, directory / "backend-capture.json")]
    for key, folder in needs.items():
        path = directory / folder / "complete.json"
        pins.append(pin(root, path))
        terminal = decode_json(path.read_bytes())
        require(
            terminal == capture["proof"][key],
            "Backend capture and original terminal disagree",
        )
        if key == "joint_backend":
            if JOINT_CONFIG_PHASE_CLASS in classes:
                results = root / f"shard-{i}-results"
                recorded = directory / folder / "config-worker-cursor.json"
                expected = verify_config_worker_cursor(root, directory / folder, terminal, result_directory=results)
                require(read_json(root, recorded.relative_to(root).as_posix()) == expected,
                        "Archived configuration Worker cursor proof changed")
                pins.extend([pin(root, recorded), pin(root, results / expected["utp_leaf"])])
            require(
                terminal["valid"] is True
                and terminal["active_timer_count"] == 0
                and terminal["protocol_version"] == 5,
                "Joint backend terminal failed",
            )
        else:
            ready = read_json(
                root, (directory / folder / "ready.json").relative_to(root).as_posix()
            )
            require(
                all(terminal.get(k) == v for k, v in ready.items())
                and terminal["backup_stopped"] is True,
                "Recovery identity or backup terminal failed",
            )
            for side in ("source", "restored"):
                peer = terminal[side]
                require(
                    peer["valid"] is True
                    and peer["active_timer_count"] == 0
                    and peer["protocol_version"] == 5
                    and peer["server_instance_id"] == ready["server_instance_id"]
                    and peer["device_id"] == ready["device_id"]
                    and peer["sync_epoch"] == ready[side + "_epoch"]
                    and peer["post_recovery_metric_count"] == int(side == "restored")
                    and peer["post_recovery_metric_name"]
                    == ("Recovery new metric" if side == "restored" else None),
                    f"Invalid {side} recovery database terminal",
                )
    return pins


def check_k60_core(core_text, expected_serial, xml_cases):
    """Cross-check native Core identities against the same shard's independently read JUnit outcomes."""
    meta = re.findall(r"(?ms)^test_suite_meta_data \{\n(.*?)^\}$", core_text)
    require(len(meta) == 1 and re.findall(r"(?m)^  scheduled_test_case_count: (\d+)$", meta[0])
            == [str(len(xml_cases))], "K60 Core suite count differs from JUnit")
    require(re.findall(r'(?m)^  device \{\s*id: "([^"\n]+)"$', meta[0]) == [expected_serial],
            "K60 Core suite belongs to another device")
    statuses = {"PASS": {"PASSED"}, "FAIL": {"FAILED", "ERROR"},
                "ERROR": {"ERROR", "FAILED"}, "SKIPPED": {"IGNORED", "SKIPPED"}}
    seen = set()
    for match in re.finditer(r"(?ms)^test_result \{\n(.*?)^\}$", core_text):
        block = match.group(1)
        # These are TextFormat strings. Decode escaped UTF-8 (including octal bytes)
        # so parameterized display names retain their full JUnit identity.
        parts = re.findall(r'(?m)^    test_(class|package|method): "((?:[^"\\\n]|\\.)*)"$', block)
        require(len(parts) == 3 and {k for k, _ in parts} == {"class", "package", "method"},
                "Missing or ambiguous K60 Core case identity")
        fields = {k: codecs.escape_decode(v.encode())[0].decode() for k, v in parts}
        identity = (fields["package"] + "." + fields["class"], fields["method"])
        require(identity in xml_cases and identity not in seen, "Unexpected or duplicate K60 Core case")
        require(re.findall(r'(?m)^    device \{\s*id: "([^"\n]+)"$', block) == [expected_serial],
                "K60 Core case belongs to another device")
        status = re.findall(r"(?m)^  test_status: (\w+)$", block)
        require(len(status) == 1 and status[0] in statuses[xml_cases[identity]["state"]],
                "K60 Core case outcome differs from JUnit")
        seen.add(identity)
    require(seen == set(xml_cases), "K60 Core case set differs from JUnit")
    suite_status = re.findall(r"(?m)^test_status: (\w+)$", core_text)
    xml_states = {row["state"] for row in xml_cases.values()}
    allowed = {"PASSED"}
    if xml_states & {"FAIL", "ERROR"}:
        allowed = {"FAILED", "ERROR"}
    elif "SKIPPED" in xml_states:
        allowed.update({"FAILED", "IGNORED", "SKIPPED"})
    require(len(suite_status) == 1 and suite_status[0] in allowed,
            "K60 Core suite did not report a matching terminal")


def original_execution(root, i, capture, plan, expected, xml_cases):
    prefix = f"shard-{i}"
    started = read_json(root, prefix + "-started.json")
    require(
        all(capture.get(k) == v for k, v in started.items())
        and all(started[k] == plan[k] for k in ("serial", "android_tree", "session_id"))
        and started["case_timeout_msec"] == 150000
        and started["gradle_timeout_seconds"] == plan["shard_seconds"][i],
        "Execution differs from original started capture",
    )
    raw_names = [
        prefix + suffix
        for suffix in (
            "-started.json",
            "-installed.json",
            "-gradle-exit.json",
            ".log",
            "-active-before.log",
            "-active-after.log",
        )
    ]
    for package in (TARGET, TEST_PACKAGE):
        raw_names.extend(
            f"{prefix}-installed-{package}-{kind}.log" for kind in ("path", "sha")
        )
    exit_record = read_json(root, prefix + "-gradle-exit.json")
    require(
        all(
            key in exit_record and key in capture and exit_record[key] == capture[key]
            for key in (
                "run_id",
                "shard_index",
                "gradle_exit_code",
                "gradle_error",
                "elapsed_seconds",
                "command_timeout_seconds",
            )
        ),
        "Original command exit capture differs from shard result",
    )
    require(
        capture["raw_sha256"]
        == {name: pin(root, root / name)["sha256"] for name in raw_names},
        "Started/installed/command output capture changed",
    )
    command = started["command"]
    require(
        command[:4]
        == [
            "./gradlew",
            "--no-daemon",
            "connectedDeviceTestAndroidTest",
            f"-Pdayforge.deviceTestScope={shard_scope(plan['serial'])}",
        ],
        "Wrong ordinary connected entry point",
    )
    args = {}
    arg_prefix = "-Pandroid.testInstrumentationRunnerArguments."
    for arg in command[4:]:
        name, sep, value = arg.removeprefix(arg_prefix).partition("=")
        require(
            arg.startswith(arg_prefix) and sep and name not in args,
            "Unexpected ordinary command argument",
        )
        args[name] = value
    fixed = {
        "numShards": "3",
        "shardIndex": str(i),
        "notClass": C25,
        "log": "false",
        "timeout_msec": "150000",
    }
    require(
        args.get("dayforgeConfigStageContract") == ("1" if any(cls == JOINT_CONFIG_PHASE_CLASS for cls, _ in expected) else None)
        and all(args.get(k) == v for k, v in fixed.items())
        and set(args) <= set(fixed) | JOINT_ARGUMENT_NAMES,
        "Unapproved runner filters or timeout",
    )
    originals = root / (prefix + "-results")
    (utp,) = originals.rglob("utp.0.log")
    (proto,) = originals.rglob("test-result.textproto")
    trace = [pin(root, utp), pin(root, proto)]
    text = utp.read_text()
    for name, value in (
        ("app_package", TARGET),
        ("test_package", TEST_PACKAGE),
        ("test_runner_class", "com.dayforge.HiltTestRunner"),
    ):
        require(
            re.findall(rf'(?m)^\s*{name}: "([^"]+)"$', text) == [value],
            "Wrong UTP ordinary package/runner",
        )
    actual_pairs = re.findall(
        r'args_map\s*\{\s*key: "([^"]+)"\s*value: "([^"]+)"\s*\}', text
    )
    actual_args = dict(actual_pairs)
    require(
        len(actual_args) == len(actual_pairs) == text.count("args_map {"),
        "Duplicate/unparsed UTP argument",
    )
    if "additionalTestOutputDir" in actual_args:
        require(
            actual_args.pop("additionalTestOutputDir")
            == f"/sdcard/Android/media/{TARGET}/additional_test_output",
            "Unexpected ordinary additional output directory",
        )
    require(
        actual_args
        == {
            **args,
            "coverage": "true",
            "coverageFile": f"/data/data/{TARGET}/coverage.ec",
        },
        "Actual UTP filter/profile/coverage differs from planned connected command",
    )
    core = proto.read_text()
    k60 = is_k60_serial(plan["serial"])
    if k60:
        from tools.run_dual_physical_acceptance import suite_device

        (device_info,) = originals.rglob("device-info.pb")
        require(device_info.parent == proto.parent == utp.parent, "K60 UTP originals must belong to one suite")
        trace.append(pin(root, device_info))
        require(suite_device(device_info.read_bytes()) == (plan["serial"], "36"),
                "K60 shard UTP serial or SDK differs")
        check_k60_core(core, plan["serial"], xml_cases)
    else:
        require(re.search(r'(?m)^\s*id: "' + re.escape(plan["serial"]) + r'"$', core),
                "Original results lack the admitted device")
    sample = read_json(root, prefix + "-installed.json")
    require(
        sample == capture["installed_sample"]
        and re.fullmatch(r"[1-9][0-9]*", sample["pid"]),
        "Missing original active PID",
    )
    gradle = (root / (prefix + ".log")).read_text(errors="replace")
    progress = re.search(r" Tests (\d+)/(\d+) completed\.", sample["progress"])
    require(
        progress
        and 0 < int(progress[1]) < int(progress[2]) == len(expected)
        and sample["progress"] in gradle,
        "No matching live progress during installed-image sample",
    )
    terminals = re.findall(r"(?m)^Finished (\d+) tests? on (.+)$", gradle)
    require(
        [count for count, _ in terminals] == [str(len(expected))]
        and (not k60 or (terminals[0][1] == "23078RKD5C - 16"
                         and sample["progress"].startswith("23078RKD5C - 16 Tests ")))
        and not re.search(
            r"Test run failed to complete|Instrumentation run failed due to .*?(?:crash|disconnect)",
            gradle,
            re.IGNORECASE,
        ),
        "Original connected execution did not finish the full shard",
    )
    if capture["gradle_exit_code"] == 0:
        require(
            re.search(r"(?m)^BUILD SUCCESSFUL\b", gradle),
            "Missing successful connected command terminal",
        )
    for label in ("before", "after"):
        path = root / f"{prefix}-active-{label}.log"
        trace.append(pin(root, path))
        require(
            path.read_text().strip() == sample["pid"],
            "Target process changed during APK observation",
        )
    for package, checksum in zip(
        (TARGET, TEST_PACKAGE), plan["ordinary_apk_sha256"], strict=True
    ):
        image = sample["packages"][package]
        location = root / f"{prefix}-installed-{package}-path.log"
        sha = root / f"{prefix}-installed-{package}-sha.log"
        trace.extend([pin(root, location), pin(root, sha)])
        require(
            re.fullmatch(r"/data/app/[A-Za-z0-9_./+=~-]+/base\.apk", image["path"])
            and location.read_text().splitlines() == ["package:" + image["path"]]
            and image["sha256"] == checksum
            and sha.read_text().split() == [checksum, image["path"]],
            "APK bytes observed in the active process differ from the admitted pair",
        )
    return {"pid": int(sample["pid"]), "utp_and_installed_pins": trace}


def ordinary_unit(root, i, expected, plan, original_pin):
    unit = {"profile": "ordinary", "shard": i, "issues": []}
    actual = {}
    try:
        unsealed = root / f"shard-{i}-interrupted.json"
        if unsealed.exists():
            unit["interruption"] = pin(root, unsealed)
            unit["issues"].append(
                "Original shard interrupted without a sealed execution"
            )
        unit["archived_ec_sha256"] = collection(root, f"shard-{i}-coverage", "*.ec")
        unit["backend"] = backend_proof(root, i, expected)
    except EVIDENCE_ERRORS as error:
        unit["issues"].append(f"Backend: {error}")
    try:
        actual = read_xml(root, f"shard-{i}-results", unit)
    except EVIDENCE_ERRORS as error:
        unit["issues"].append(f"Original XML: {error}")
    try:
        log = root / f"ordinary-partition-{i}.log"
        unit["filtered_discovery"] = pin(root, log)
        require(
            unit["filtered_discovery"]["sha256"]
            == plan["ordinary_discovery_sha256"][log.name],
            "Changed ordinary discovery",
        )
        require(
            discover(log.read_text()) == expected,
            "Actual ordinary discovery differs from fixed shard minus C25",
        )
        capture = read_json(root, f"shard-{i}-capture.json")
        unit["capture"] = pin(root, root / f"shard-{i}-capture.json")
        unit["connected_exit_code"] = capture["gradle_exit_code"]
        unit["capture_status"] = capture["status"]
        unit["execution_issues"] = capture["issues"]
        unit["gradle_error"] = capture.get("gradle_error")
        unit["elapsed_seconds"] = capture.get("elapsed_seconds")
        require(
            capture["run_id"] == root.name
            and type(capture["shard_index"]) is int
            and capture["shard_index"] == i,
            "Another shard/run supplied the receipt",
        )
        require(
            capture["original_discovery_sha256"] == original_pin["sha256"]
            and capture["discovery_sha256"] == unit["filtered_discovery"]["sha256"],
            "Discovery receipt mismatch",
        )
        unit["connected_log"] = pin(root, root / f"shard-{i}.log")
        require(
            capture["gradle_log_sha256"] == unit["connected_log"]["sha256"],
            "Connected execution log changed",
        )
        require(
            capture["apk_sha256"] == plan["ordinary_apk_sha256"],
            "Ordinary APK pair differs",
        )
        require(
            capture["command_timeout_seconds"] == plan["shard_seconds"][i],
            "Outer shard budget differs from plan",
        )
        require(
            capture["xml_sha256"] == unit["original_xml_sha256"],
            "Original XML differs from execution receipt",
        )
        require(
            capture_cases(capture["expected"]) == expected
            and capture_cases(capture["actual"]) == set(actual)
            and capture_cases(capture["missing"]) == expected - set(actual)
            and capture_cases(capture["unexpected"]) == set(actual) - expected,
            "Capture/actual method sets differ",
        )
        unit["ec"] = ordinary_ec(root, i, plan["ordinary_apk_sha256"])
        unit["execution"] = original_execution(root, i, capture, plan, expected, actual)
        require(
            type(capture["gradle_exit_code"]) is int
            and capture["gradle_exit_code"] == 0
            and capture["status"] == "passed"
            and capture["issues"] == [],
            "Original shard did not pass",
        )
    except EVIDENCE_ERRORS as error:
        unit["issues"].append(str(error))
    unit_rows(unit, expected, actual)
    return unit


def worker_unit(root, worker_run, plan, partitions):
    from tools.companion_full_worker import validate_worker

    unit = {"profile": "real_worker", "issues": []}
    actual = {}
    try:
        worker_root = (
            Path(plan["worker_checkout"])
            / "android/app/build/reports/dayforge-device"
            / plan["worker_run_id"]
        )
        require(
            worker_run is not None
            and worker_root.is_absolute()
            and worker_root.resolve() == worker_root
            and Path(worker_run) == worker_root
            and Path(worker_run) != root,
            "Wrong real Worker run",
        )
        worker_run = Path(worker_run)
        unit["run_id"] = worker_run.name
        try:
            actual = read_xml(worker_run, "results", unit)
        except EVIDENCE_ERRORS as error:
            unit["issues"].append(f"Original Worker XML: {error}")
        proof = validate_worker(
            worker_run,
            session_id=plan["session_id"],
            android_tree=plan["android_tree"],
            partitions=partitions,
            **({"expected_serial": plan["serial"]} if is_k60_serial(plan["serial"]) else {}),
        )
        unit["capture"] = pin(worker_run, worker_run / "c25.json")
        require(
            all(
                proof["source"]["trees"][key] == plan["source_trees"][key]
                for key in ("android", "contracts", "docs/designs/examples")
            ),
            "Worker source or packaged resources differ",
        )
        unit["whole_suite_matches"] = proof["whole_suite_matches"]
        unit["process_ids"] = proof["process_ids"]
        unit["connected_exit_code"] = proof["exit_code"]
        whole_log = worker_run / "worker-whole-discovery.log"
        unit["whole_discovery"] = pin(worker_run, whole_log)
        require(
            proof["whole_suite_matches"] is True
            and unit["whole_discovery"]["sha256"]
            == proof["worker_whole_discovery_sha256"]
            and discover(whole_log.read_text()) == set.union(*partitions.values()),
            "Real Worker full discovery differs",
        )
        require(
            proof["passed"] is True
            and proof["cleanup_completed"] is True
            and type(proof["exit_code"]) is int
            and proof["exit_code"] == 0
            and len(proof["process_ids"]) == 1
            and type(proof["process_ids"][0]) is int
            and proof["process_ids"][0] > 0,
            "Real Worker exit/cleanup/same-process evidence not successful",
        )
    except EVIDENCE_ERRORS as error:
        unit["issues"].append(str(error))
    unit_rows(unit, C25_METHODS, actual)
    return unit


def verify_cleanup(root, session_id, cleanup):

    require(cleanup is True, "Ordinary testbed cleanup did not return successfully")
    proof = validate_final_cleanup(root, session_id=session_id)
    return {
        "capture": pin(root, root / "final-cleanup.json"),
        "prefix": proof["prefix"],
    }


CONFIG_PHASE_SOURCE = "app/src/androidTest/java/com/dayforge/data/repository/RealBackendConfigPhasesTest.kt"


DIRECT_SENDER_PHASE_SOURCE = "app/src/androidTest/java/com/dayforge/data/repository/NextConfigDirectSenderPhasesTest.kt"


def frozen_config_phase_members(repo, plan, source, cls):
    # Consult the original Git tree even if every phase is missing from the supplied logs.
    commit, tree = plan["source_commit"], plan["android_tree"]
    require(all(re.fullmatch(r"[0-9a-f]{40}", value) for value in (commit, tree)), "Invalid configuration source freeze")
    actual = subprocess.check_output(["git", "-C", repo, "rev-parse", f"{commit}:android"], text=True, timeout=15)
    require(actual.strip() == tree, "Configuration discovery source tree differs")
    entry = subprocess.check_output(["git", "-C", repo, "ls-tree", tree, "--", source],
                                    text=True, timeout=15)
    if not entry:
        return None
    require(re.fullmatch(r"100644 blob [0-9a-f]{40}\t" + re.escape(source) + r"\n", entry),
            "Invalid configuration phase class in the frozen Android tree")
    current, label, _ = CONFIG_PHASE_GROUPS[cls]
    if cls != DIRECT_SENDER_PHASE_CLASS:
        return current, label
    blob = entry.split()[2]
    text = subprocess.check_output(["git", "-C", repo, "cat-file", "blob", blob], text=True, timeout=15)
    stages = re.findall(r"^[ \t]*@Test\(\s*timeout\s*=\s*150_?000\s*\)\s+fun (phase\d+\w+)\(\)\s*=\s*selected\(\)\.execute\((\d+)\)\s*$",
                        text, re.MULTILINE)
    names = [name for name, _ in stages]
    require(len(stages) == len(re.findall(r"^[ \t]*@Test\b", text, re.MULTILINE)) and len(set(names)) == len(names)
            and [int(index) for _, index in stages] == list(range(1, len(stages) + 1)),
            "Unknown direct sender phase declarations in frozen source")
    legacy = ("phase1CreateOriginalGroup", "phase2AcceptDeletionPrerequisites", "phase3VerifyGoalCreates",
              "phase4VerifyActivityCreates", "phase5VerifyLinkCreates", "phase6ReplayOriginalAckAgainstLaterGroup")
    if tuple(names) == legacy:
        return frozenset((cls, name) for name in names), "All six original direct sender phases"
    require(names == sorted(name for _, name in current), "Unknown direct sender phase contract in frozen source")
    return current, label


def k60_identity(root, plan):
    observed = plan["physical_identity"]
    properties = {"ro.product.model": "23078RKD5C", "ro.product.device": "corot", "ro.build.version.sdk": "36"}
    require(set(observed) == set(properties), "K60 physical identity fields differ")
    pins = {}
    for name, value in properties.items():
        record = observed[name]
        leaf = record["log"]
        require(isinstance(leaf, str) and Path(leaf).name == leaf, "Invalid K60 device property path")
        path = root / leaf
        proof = pin(root, path)
        require(proof["sha256"] == record["sha256"] and path.read_text().splitlines() == [value],
                "K60 physical model, hardware or SDK differs")
        pins[name] = proof
    return pins


def finalize(
    gate,
    *,
    session_id,
    android_tree,
    full_discovery,
    partitions,
    ordinary_receipts,
    worker_run,
    coverage,
    cleanup,
):
    """Independently reconstruct original method outcomes. In-memory receipts cannot replace raw artifacts."""
    root = gate.run
    is_k60 = is_k60_serial(gate.serial)
    report = {
        "format": 1,
        "session_id": session_id,
        "android_tree": android_tree,
        "run_id": root.name,
        "scope": "k60_full_three_shards_and_worker" if is_k60 else "companion_full_three_shards_and_worker",
        "is_p1_admission": False,
        "ordinary_full": False,
        "issues": [],
        "units": [],
        "discovery": {},
    }
    issues = report["issues"]
    try:
        plan = read_json(root, "special-plan.json")
        report["plan"] = pin(root, root / "special-plan.json")
        require(
            plan["format"] == 1
            and plan["session_id"] == session_id
            and plan["android_tree"] == android_tree
            and plan["serial"] == gate.serial
            and len(plan["ordinary_apk_sha256"]) == 2
            and all(valid_hash(h) for h in plan["ordinary_apk_sha256"]),
            "Frozen session/source/device/APKs differ",
        )
        require(
            plan["shard_seconds"] == list(shard_budgets(gate.serial))
            and plan["session_seconds"] == session_seconds(gate.serial)
            and plan["ordinary_method_ms"] == 150000,
            "Unapproved ordinary shard budgets/deadline",
        )
        initial = read_json(root, "session.json")
        require(
            initial.get("session_id") == session_id
            and initial.get("source_commit") == plan["source_commit"]
            and all(plan.get(key) == value for key, value in initial.items()),
            "Frozen source/session changed after preflight",
        )
        if is_k60:
            report["physical_identity"] = k60_identity(root, plan)
        report["source_commit"] = plan["source_commit"]
        report["ordinary_apks"] = archived_apks(root, plan)
    except EVIDENCE_ERRORS as error:
        issues.append(f"Frozen plan: {error}")
        plan = locals().get("plan", {})
    discovered = {}
    for name in ["discovery.log", *(f"partition-{i}.log" for i in range(SHARDS))]:
        try:
            path = root / name
            report["discovery"][name] = pin(root, path)
            discovered[name] = discover(path.read_text())
            require(
                report["discovery"][name]["sha256"] == plan["discovery_sha256"][name],
                "Raw discovery changed",
            )
        except EVIDENCE_ERRORS as error:
            issues.append(f"{name}: {error}")
    whole = discovered.get("discovery.log", set())
    raw_partitions = {
        i: discovered.get(f"partition-{i}.log", set()) for i in range(SHARDS)
    }
    try:
        supplied = (
            discover(Path(full_discovery).read_text())
            if isinstance(full_discovery, (str, Path))
            else full_discovery
        )
        require(whole and whole == supplied, "Whole discovery mismatch")
        require(
            set(partitions) == set(raw_partitions), "Incomplete original shard list"
        )
        for i, methods in raw_partitions.items():
            supplied = (
                partitions[i][0] if isinstance(partitions[i], tuple) else partitions[i]
            )
            require(methods and methods == supplied, f"Original shard {i} mismatch")
        union = set.union(*raw_partitions.values())
        require(
            union == whole and sum(map(len, raw_partitions.values())) == len(whole),
            "Original partitions overlap or omit discovered methods",
        )
        for cls, source, result in (
            (JOINT_CONFIG_PHASE_CLASS, CONFIG_PHASE_SOURCE, "config_phases_owner_shard"),
            (DIRECT_SENDER_PHASE_CLASS, DIRECT_SENDER_PHASE_SOURCE, "direct_sender_phases_owner_shard"),
        ):
            frozen = frozen_config_phase_members(gate.repo, plan, source, cls)
            if frozen is None:
                require(not any(case[0] == cls for cases in raw_partitions.values() for case in cases),
                        f"Configuration discovery differs from frozen source: {cls}")
                continue
            expected, label = frozen
            owner = phase_members_shard(raw_partitions, cls, expected, label, required=True)
            if owner is not None:
                report[result] = owner
        require(
            {case for case in whole if case[0] == C25} == C25_METHODS,
            "Original C25 class membership changed",
        )
    except EVIDENCE_ERRORS as error:
        issues.append(f"Discovery reconciliation: {error}")

    for i, methods in raw_partitions.items():
        report["units"].append(
            ordinary_unit(
                root,
                i,
                methods - C25_METHODS,
                plan,
                report["discovery"].get(f"partition-{i}.log", {}),
            )
        )
    report["units"].append(worker_unit(root, worker_run, plan, raw_partitions))
    if (root / "worker-error.json").exists():
        issues.append(
            "Original Worker execution reported an error; see worker-error.json"
        )
    try:
        require(
            len(ordinary_receipts) == SHARDS, "Missing returned ordinary shard receipts"
        )
        for i, receipt in enumerate(ordinary_receipts):
            require(
                receipt == read_json(root, f"shard-{i}-capture.json"),
                f"Returned shard {i} receipt differs",
            )
    except EVIDENCE_ERRORS as error:
        issues.append(f"Ordinary command termination: {error}")
    try:
        coverage_proof = read_json(root, "companion-full-coverage.json")
        report["coverage"] = pin(root, root / "companion-full-coverage.json")
        report["coverage_issues"] = coverage_proof["issues"]
        require(
            coverage_proof == coverage
            and coverage_proof["passed"] is True
            and coverage_proof["issues"] == [],
            "Three-shard calibration unsuccessful",
        )
        verify_coverage(root, coverage_proof, plan["ordinary_apk_sha256"])
    except EVIDENCE_ERRORS as error:
        issues.append(f"Coverage: {error}")
    try:
        report["cleanup"] = verify_cleanup(root, session_id, cleanup)
    except EVIDENCE_ERRORS as error:
        issues.append(f"Cleanup: {error}")

    try:
        warnings = companion_full_warnings.audit(root)
        report["compiler_resource_warnings"] = warnings
        require(
            warnings["passed"],
            "Missing terminal evidence or compiler/resource warning budget exceeded",
        )
    except companion_full_warnings.ERRORS as error:
        issues.append(f"Gradle warnings: {error}")

    states = Counter(row["state"] for unit in report["units"] for row in unit["cases"])
    report["summary"] = {
        "discovered": len(whole),
        "original_shard_counts": [len(x) for x in raw_partitions.values()],
        "expected_rows": sum(states.values()),
        "reported_rows": sum(states.values()) - states["NOT_REPORTED"],
        "states": dict(sorted(states.items())),
    }
    if sum(states.values()) != len(whole):
        issues.append("Accounted row count differs from whole discovery")
    passed = (
        bool(whole)
        and not issues
        and all(not unit["issues"] for unit in report["units"])
    )
    report["passed"] = passed
    profile = "k60_full" if is_k60 else "companion_full"
    report["status"] = profile + ("_passed" if passed else "_not_passed")
    ledger = root / "companion-full-results.json"
    immutable_json(ledger, report)
    if passed:
        immutable_json(
            root / "companion-full-complete.json",
            {
                "format": 1,
                "status": report["status"],
                "session_id": session_id,
                "android_tree": android_tree,
                "run_id": root.name,
                "ledger": pin(root, ledger),
                "is_p1_admission": False,
                "ordinary_full": False,
            },
        )
    return report
