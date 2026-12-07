"""Ordinary, covered shards of the companion verification. The caller owns verification_lock,
discovery of the unfiltered suite, backend lifetime, interruption handling and final verdict.
"""

import hashlib
import json
import math
import os
import re
import shutil
import tempfile
import threading
import time
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

from tools.android_joint_backend import JOINT_ARGUMENT_NAMES
from tools.run_android_tests import (
    COMPONENT,
    COVERAGE_INPUT,
    RESULTS,
    SHARDS,
    TARGET,
    TEST_PACKAGE,
    check_global_arguments,
    digest,
    discover,
)

C25 = "com.dayforge.widget.RealWidgetRefreshLifecycleTest"
BUDGETS = (855 * 60, 950 * 60, 785 * 60)
MI6_SERIAL = "8e5ab60e"
K60_SERIAL_SHA256 = "2f2aa9aff861690ee5675f2a7aa040c6e566f406948664296aeae8688c804a17"
K60_BUDGETS = (9 * 3600, 10 * 3600, 9 * 3600)
K60_POPUP_QUERY = ("shell", "cmd", "appops", "get", "--user", "0", TARGET, "10021")
PREFIX = "-Pandroid.testInstrumentationRunnerArguments."
ADDITIONAL = "outputs/connected_android_test_additional_output/deviceTestAndroidTest"
PACKAGES = (TARGET, TEST_PACKAGE)
PROGRESS_POLL_SECONDS = 3


def _require(condition, message):
    if not condition:
        raise ValueError(message)


def is_k60_serial(serial):
    return isinstance(serial, str) and hashlib.sha256(serial.encode()).hexdigest() == K60_SERIAL_SHA256


def shard_scope(serial):
    if serial == MI6_SERIAL:
        return "companion-full"
    if is_k60_serial(serial):
        return "k60-full"
    raise ValueError("Unapproved physical device for the full session")


def shard_budgets(serial):
    return K60_BUDGETS if shard_scope(serial) == "k60-full" else BUDGETS


def session_seconds(serial):
    # Two builds, C25, coverage, backend startup and cleanup in addition to shard time.
    return sum(shard_budgets(serial)) + 2 * 3600 + 2700 + 1800


def _write(path, value):
    # Publish a complete immutable receipt. A killed process cannot leave a partial JSON receipt.
    with tempfile.NamedTemporaryFile("w", dir=path.parent, delete=False) as handle:
        temp = Path(handle.name)
        try:
            json.dump(value, handle, indent=2, ensure_ascii=False, allow_nan=False)
            handle.write("\n")
            handle.flush()
            os.fsync(handle.fileno())
            os.link(temp, path)
        finally:
            temp.unlink(missing_ok=True)


def _read(path):
    digest(path)
    return json.loads(path.read_text())


def _session_fields(gate):
    session = _read(gate.run / "session.json")
    return {key: session[key] for key in ("session_id", "android_tree")}


def _hashes(gate):
    return [digest(path) for path in gate.apks()]


def _admitted(gate, hashes):
    data = _read(gate.run / "ordinary-apks/manifest.json")
    _require(
        data["run_id"] == gate.run.name
        and all(data[k] == v for k, v in _session_fields(gate).items()),
        "APK admission from another run",
    )
    admitted = []
    for package in PACKAGES:
        item = data["packages"][package]
        archived = gate.run / "ordinary-apks" / (package + ".apk")
        _require(
            item["sha256"] == digest(archived)
            and item["path"] == str(archived.relative_to(gate.run)),
            "Frozen covered APK changed",
        )
        admitted.append(item["sha256"])
    _require(
        admitted == list(hashes) == _hashes(gate),
        "Covered build inputs differ from admitted APKs",
    )


def archive_ordinary_apks(gate):
    """Seal the already built, covered and signed pair before installation; return target/test SHA-256."""
    hashes = _hashes(gate)
    archive = gate.run / "ordinary-apks"
    if (archive / "manifest.json").is_file():
        _admitted(gate, hashes)
        return hashes
    archive.mkdir(exist_ok=False)
    sdk = os.environ.get("ANDROID_HOME") or os.environ["ANDROID_SDK_ROOT"]
    build_tools = Path(sdk) / "build-tools/36.0.0"
    records = {}
    for package, source, expected in zip(PACKAGES, gate.apks(), hashes, strict=True):
        path = archive / (package + ".apk")
        shutil.copyfile(source, path)
        _require(digest(path) == expected, "Covered APK changed while archiving")
        badging = gate.execute(
            "ordinary-badging-" + package,
            [str(build_tools / "aapt"), "dump", "badging", str(path)],
        )
        signature = gate.execute(
            "ordinary-signing-" + package,
            [str(build_tools / "apksigner"), "verify", "--print-certs", str(path)],
        )
        manifest = gate.execute(
            "ordinary-manifest-" + package,
            [
                str(build_tools / "aapt"),
                "dump",
                "xmltree",
                str(path),
                "AndroidManifest.xml",
            ],
        )
        _require(
            badging.read_text().startswith("package: name='" + package + "'"),
            "Unexpected covered APK package",
        )
        signers = re.findall(
            r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]{64})$",
            signature.read_text(),
            re.MULTILINE,
        )
        _require(len(signers) == 1, "Expected a single covered APK signer")
        xml = manifest.read_text()
        if package == TARGET:
            _require(
                '"androidx.work.WorkManagerInitializer"' in xml,
                "Missing ordinary WorkManager initializer",
            )
            with zipfile.ZipFile(path) as apk:
                _require(
                    any(
                        b"$jacocoInit" in apk.read(name)
                        for name in apk.namelist()
                        if re.fullmatch(r"classes(?:\d+)?\.dex", name)
                    ),
                    "Missing covered target probes",
                )
        else:
            blocks = re.split(r"(?m)^\s*E: ", xml)
            _require(
                any(
                    block.startswith("instrumentation ")
                    and '"com.dayforge.HiltTestRunner"' in block
                    and '"' + TARGET + '"' in block
                    for block in blocks
                ),
                "Missing ordinary runner/target pair",
            )
        records[package] = {
            "path": str(path.relative_to(gate.run)),
            "sha256": expected,
            "certificate_sha256": signers[0],
            "source_path": str(source),
        }
    _require(
        len({item["certificate_sha256"] for item in records.values()}) == 1,
        "Covered APK signatures differ",
    )
    _write(
        archive / "manifest.json",
        {"run_id": gate.run.name, **_session_fields(gate), "packages": records},
    )
    _admitted(gate, hashes)
    return hashes


def _installed(gate, name, hashes, packages=PACKAGES, *, user=None):
    result = {}
    user_args = ("--user", str(user)) if user is not None else ()
    for package, expected in zip(packages, hashes, strict=True):
        listing = (
            gate.adb_command(f"{name}-{package}-path", "shell", "pm", "path", *user_args, package)
            .read_text()
            .splitlines()
        )
        _require(
            len(listing) == 1
            and re.fullmatch(
                r"package:/data/app/[A-Za-z0-9_./+=~-]+/base\.apk", listing[0]
            ),
            f"Unexpected installed APK paths for {package}",
        )
        apk = listing[0].removeprefix("package:")
        sha = (
            gate.adb_command(f"{name}-{package}-sha", "shell", "sha256sum", apk)
            .read_text()
            .split()
        )
        _require(sha == [expected, apk], f"Installed image mismatch for {package}")
        result[package] = {"path": apk, "sha256": expected}
    return result


def _pairs(cases):
    return [list(pair) for pair in sorted(cases)]


def _filters(index):
    if type(index) is not int or index not in range(SHARDS):
        raise ValueError("Expected a fixed ordinary shard index")
    return {
        "numShards": str(SHARDS),
        "shardIndex": str(index),
        "notClass": C25,
        "timeout_msec": "150000",
    }


def discover_ordinary(gate, partitions, apk_sha256):
    """Actual log-only discovery for the admitted APK, one filtered runner invocation per fixed shard."""
    check_global_arguments(gate.repo)
    _admitted(gate, apk_sha256)
    _require(set(partitions) == set(range(SHARDS)), "Missing original partitions")
    unfiltered = discover((gate.run / "discovery.log").read_text())
    originals = []
    for i in range(SHARDS):
        cases, proof = partitions[i]
        _require(
            proof == gate.run / f"partition-{i}.log"
            and discover(proof.read_text()) == cases,
            "Original partition differs from native discovery",
        )
        originals.append(cases)
    _require(
        set.union(*originals) == unfiltered
        and sum(map(len, originals)) == len(unfiltered)
        and len([case for case in unfiltered if case[0] == C25]) == 3,
        "Unfiltered partition proof is incomplete",
    )
    marker = gate.run / "ordinary-discovery-installed.json"
    if marker.exists():
        evidence = _read(marker)
        _require(
            evidence["run_id"] == gate.run.name
            and [evidence["packages"][p]["sha256"] for p in PACKAGES]
            == list(apk_sha256),
            "Changed discovery admission",
        )
        if any(
            not (gate.run / f"ordinary-partition-{i}.log").exists()
            for i in range(SHARDS)
        ):
            # An interrupted preflight may have left a different installed profile. Current
            # admission is required before performing any further device discovery.
            _installed(gate, f"ordinary-discovery-resume-{time.time_ns()}", apk_sha256)
    else:
        _write(
            marker,
            {
                "run_id": gate.run.name,
                "packages": _installed(gate, "ordinary-discovery", apk_sha256),
            },
        )
    ordinary = {}
    for i, original in enumerate(originals):
        expected = {case for case in original if case[0] != C25}
        name = f"ordinary-partition-{i}"
        log = gate.run / (name + ".log")
        if not log.exists():
            extras = ["-e", "log", "true"]
            for key, value in _filters(i).items():
                extras.extend(["-e", key, value])
            gate.adb_command(
                name,
                "shell",
                "am",
                "instrument",
                "-w",
                "-r",
                *extras,
                COMPONENT,
                timeout=150,
            )
        actual = discover(log.read_text())
        _require(
            actual == expected,
            f"Ordinary shard {i} discovery missing={_pairs(expected - actual)} unexpected={_pairs(actual - expected)}",
        )
        ordinary[i] = (actual, log)
    _admitted(gate, apk_sha256)
    return ordinary


def _joint_arguments(arguments):
    seen = set()
    for argument in arguments:
        key, sep, value = argument.removeprefix(PREFIX).partition("=")
        _require(
            argument.startswith(PREFIX) and sep and key in JOINT_ARGUMENT_NAMES and key not in seen,
            "Unexpected joint runner argument",
        )
        seen.add(key)
        if key == "dayforgeConfigStageContract":
            _require(value == "1", "Invalid configuration phase contract")
        elif key.endswith("Port"):
            _require(
                re.fullmatch(r"[1-9][0-9]{3,4}", value) and 1024 <= int(value) <= 65535,
                "Invalid joint port",
            )
        else:
            _require(
                re.fullmatch(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}", value),
                "Invalid public joint identity",
            )
    return list(arguments)


def _rotate(gate, prefix):
    gate.rotate(RESULTS, prefix + "-results")
    gate.rotate(COVERAGE_INPUT, prefix + "-coverage")
    path = gate.build / ADDITIONAL
    if path.exists():
        _require(path.is_dir() and path.resolve() == path, "Unsafe additional output")
        path.rename(gate.run / (prefix + "-additional"))


def _observe_install(gate, index, expected_count, hashes, done, outcome):
    """One read-only sample after real test progress, under the caller's device lock."""
    name = f"shard-{index}"
    log = gate.run / (name + ".log")
    # Keep a file offset. Never rescan a multi-hour Gradle log at each notification.
    position = 0
    tail = ""
    pattern = re.compile(r"^.+ Tests (\d+)/(\d+) completed\. ", re.MULTILINE)
    try:
        while not done.is_set():
            if log.exists():
                with log.open(encoding="utf-8", errors="replace") as stream:
                    stream.seek(position)
                    text = tail + stream.read()
                    position = stream.tell()
                start = next(
                    (
                        m
                        for m in pattern.finditer(text)
                        if 0 < int(m[1]) < expected_count
                        and int(m[2]) == expected_count
                    ),
                    None,
                )
                if start is not None:

                    def pid(label):
                        raw = (
                            gate.adb_command(
                                f"{name}-active-{label}", "shell", "pidof", TARGET
                            )
                            .read_text()
                            .strip()
                        )
                        _require(
                            re.fullmatch(r"[1-9][0-9]*", raw),
                            "Cannot corroborate active target PID",
                        )
                        return raw

                    before = pid("before")
                    packages = _installed(gate, name + "-installed", hashes)
                    _require(
                        before == pid("after") and not done.is_set(),
                        "Target exited during installed-image sample",
                    )
                    outcome.update(
                        {
                            "progress": start[0].strip(),
                            "pid": before,
                            "packages": packages,
                        }
                    )
                    if is_k60_serial(gate.serial):
                        # This observation follows UTP reinstallation and is diagnostic only.
                        try:
                            log = gate.adb_command(name + "-utp-popup", *K60_POPUP_QUERY, timeout=5)
                            outcome["popup_observation_sha256"] = digest(log)
                        except (OSError, ValueError) as error:
                            outcome["popup_observation_error"] = str(error)
                    break
                tail = text.split("\n")[-1]
            done.wait(PROGRESS_POLL_SECONDS)
        _require(
            "packages" in outcome,
            "No installed-image sample within the active test run",
        )
    except (OSError, ValueError) as error:
        outcome["error"] = str(error)
    _write(gate.run / (name + "-installed.json"), outcome)


def _artifact_hashes(gate, files, issues):
    hashes = {}
    for path in sorted(files):
        try:
            _require(
                path.resolve() == path and path.is_relative_to(gate.run),
                "Unsafe captured artifact",
            )
            hashes[path.relative_to(gate.run).as_posix()] = digest(path)
        except (OSError, ValueError) as error:
            issues.append(str(error))
    return hashes


def _xml_summary(files, issues):
    actual = set()
    failures = []
    if len(files) != 1:
        issues.append("Expected one physical-device JUnit XML")
    for path in files:
        try:
            _require(not path.is_symlink(), "Linked physical-device XML")
            counters = {"failures": 0, "errors": 0, "skipped": 0}
            rows = 0
            stack = []
            suite = None
            for event, row in ET.iterparse(path, events=("start", "end")):
                if event == "start":
                    stack.append(row.tag)
                    if len(stack) == 1:
                        _require(row.tag == "testsuite", "Missing JUnit testsuite")
                        suite = row
                    continue
                is_case = stack == ["testsuite", "testcase"]
                stack.pop()
                if not is_case:
                    continue
                rows += 1
                pair = (row.get("classname", ""), row.get("name", ""))
                if not all(field.strip() for field in pair):
                    issues.append("Testcase without complete identity")
                    continue
                if pair in actual:
                    issues.append("Duplicate XML identity: " + str(pair))
                actual.add(pair)
                try:
                    elapsed = float(row.attrib["time"])
                    _require(
                        math.isfinite(elapsed) and elapsed >= 0,
                        "Invalid testcase duration",
                    )
                except (KeyError, ValueError) as error:
                    issues.append(f"{pair}: {error}")
                outcomes = []
                for tag, counter in (
                    ("failure", "failures"),
                    ("error", "errors"),
                    ("skipped", "skipped"),
                ):
                    for child in row.findall(tag):
                        counters[counter] += 1
                        first = (
                            (child.text or "")
                            .lstrip()
                            .partition("\n")[0]
                            .partition(":")[0]
                        )
                        exception = child.get("type") or first
                        outcomes.append({"kind": tag, "exception": exception[:240]})
                if len(outcomes) > 1:
                    issues.append("Multiple terminal outcomes: " + str(pair))
                if outcomes:
                    failures.append({"case": list(pair), "outcomes": outcomes})
            if not rows or rows != int(suite.attrib["tests"]):
                issues.append("XML test count mismatch")
            if any(
                int(suite.attrib[name]) != count for name, count in counters.items()
            ):
                issues.append("XML outcome counters differ from testcase children")
            if counters["skipped"]:
                issues.append("XML contains skipped tests")
        except (OSError, ET.ParseError, ValueError, KeyError) as error:
            issues.append(f"{path.name}: {error}")
    return actual, failures


def _replay(gate, capture, index, expected, hashes, ordinary_log, original_log):
    receipt = _read(capture)
    _require(
        receipt["run_id"] == gate.run.name
        and all(receipt[k] == v for k, v in _session_fields(gate).items())
        and receipt["serial"] == gate.serial
        and receipt["command_timeout_seconds"] == receipt["gradle_timeout_seconds"] == shard_budgets(gate.serial)[index]
        and f"-Pdayforge.deviceTestScope={shard_scope(gate.serial)}" in receipt["command"]
        and receipt["shard_index"] == index
        and receipt["expected"] == _pairs(expected)
        and receipt["apk_sha256"] == list(hashes)
        and receipt["discovery_sha256"] == digest(ordinary_log)
        and receipt["original_discovery_sha256"] == digest(original_log),
        "Incompatible persisted shard capture",
    )
    for records in (
        receipt["xml_sha256"],
        receipt["coverage_sha256"],
        receipt["raw_sha256"],
    ):
        for relative, expected_hash in records.items():
            path = gate.run / relative
            _require(
                path.is_relative_to(gate.run)
                and path.resolve() == path
                and digest(path) == expected_hash,
                "Persisted shard evidence changed",
            )
    return receipt


def run_ordinary_shard(gate, index, ordinary, apk_sha256, joint_arguments):
    """Execute once under the session lock. Return red captures too; never automatically repeat a shard."""
    filters = _filters(index)
    name = f"shard-{index}"
    expected, discovery_log = ordinary[index]
    original_log = gate.run / f"partition-{index}.log"
    _require(
        discovery_log == gate.run / f"ordinary-partition-{index}.log"
        and {c for c in discover(original_log.read_text()) if c[0] != C25}
        == discover(discovery_log.read_text())
        == expected,
        "Native shard identity admission changed",
    )
    capture_path = gate.run / (name + "-capture.json")
    if capture_path.exists():
        return _replay(
            gate, capture_path, index, expected, apk_sha256, discovery_log, original_log
        )
    check_global_arguments(gate.repo)
    _admitted(gate, apk_sha256)
    _require(
        gate.serial and gate.serial == os.environ.get("ANDROID_SERIAL"),
        "Missing pinned physical serial",
    )
    budget = shard_budgets(gate.serial)[index]
    argv = [
        "./gradlew",
        "--no-daemon",
        "connectedDeviceTestAndroidTest",
        f"-Pdayforge.deviceTestScope={shard_scope(gate.serial)}",
        *(PREFIX + key + "=" + value for key, value in filters.items()),
        PREFIX + "log=false",
        *_joint_arguments(joint_arguments),
    ]
    started = {
        "format": 1,
        "run_id": gate.run.name,
        **_session_fields(gate),
        "shard_index": index,
        "serial": gate.serial,
        "expected": _pairs(expected),
        "apk_sha256": list(apk_sha256),
        "command": argv,
        "command_timeout_seconds": budget,
        "gradle_timeout_seconds": budget,
        "case_timeout_msec": 150000,
        "discovery_sha256": digest(discovery_log),
        "original_discovery_sha256": digest(original_log),
        "started_unix_seconds": time.time(),
    }
    _require(
        not (gate.run / (name + ".log")).exists(),
        "A Gradle attempt already exists for this shard",
    )
    _write(gate.run / (name + "-started.json"), started)
    _rotate(gate, name + "-prior")
    done = threading.Event()
    installed = {}
    observer = threading.Thread(
        target=_observe_install,
        args=(gate, index, len(expected), apk_sha256, done, installed),
    )
    observer.start()
    began = time.monotonic()
    gradle_error = None
    code = None
    interrupt = None
    try:
        gate.execute(name, argv, budget)
        code = 0
    except (ValueError, OSError, KeyboardInterrupt) as error:
        gradle_error = str(error) or type(error).__name__
        match = re.fullmatch(r"Command failed \((-?\d+)\); see .+", gradle_error)
        if match:
            code = int(match[1])
        if isinstance(error, KeyboardInterrupt):
            interrupt = error
    finally:
        elapsed = time.monotonic() - began
        done.set()
        observer.join()
        _rotate(gate, name)
    exit_record = gate.run / (name + "-gradle-exit.json")
    _write(
        exit_record,
        {
            "run_id": gate.run.name,
            "shard_index": index,
            "gradle_exit_code": code,
            "gradle_error": gradle_error,
            "elapsed_seconds": elapsed,
            "command_timeout_seconds": budget,
        },
    )
    issues = []
    log = gate.run / (name + ".log")
    xmls = sorted((gate.run / (name + "-results")).glob("TEST-*.xml"))
    ecs = sorted((gate.run / (name + "-coverage")).rglob("*.ec"))
    xml_hashes = _artifact_hashes(gate, xmls, issues)
    coverage_hashes = _artifact_hashes(gate, ecs, issues)
    if len(coverage_hashes) != 1:
        issues.append("Expected one nonempty coverage EC")
    sample_logs = sorted(gate.run.glob(name + "-installed-*.log")) + sorted(
        gate.run.glob(name + "-active-*.log")
    )
    raw = _artifact_hashes(
        gate,
        [
            *sample_logs,
            exit_record,
            log,
            gate.run / (name + "-installed.json"),
            gate.run / (name + "-started.json"),
        ],
        issues,
    )
    actual, failures = _xml_summary(xmls, issues)
    missing, unexpected = expected - actual, actual - expected
    if missing or unexpected:
        issues.append("XML native discovery identity mismatch")
    if "packages" not in installed:
        issues.append(installed.get("error", "Installed-image sampling failed"))
    try:
        _admitted(gate, apk_sha256)
    except (ValueError, OSError, KeyError) as error:
        issues.append(str(error))
    gradle_text = log.read_text(errors="replace") if log.is_file() else ""
    finished_counts = re.findall(
        r"^Finished ([0-9]+) tests on [^\r\n]+$", gradle_text, re.MULTILINE
    )
    if finished_counts != [str(len(expected))]:
        issues.append(
            "Missing single-device UTP completion for the discovered case count"
        )
    if re.search(
        r"^.*(?:Test run failed to complete|Instrumentation run failed due to .*(?:crash|disconnect))",
        gradle_text,
        re.IGNORECASE | re.MULTILINE,
    ):
        issues.append("UTP reported incomplete or crashed instrumentation")
    status = "passed"
    if failures and code == 1 and "There were failing tests." in gradle_text:
        status = "assertion_failed"
    elif failures or code != 0:
        issues.append(
            "Gradle exit and native test outcomes do not establish a completed test run"
        )
    if issues:
        status = "incomplete"
    receipt = {
        **started,
        "finished_unix_seconds": time.time(),
        "elapsed_seconds": elapsed,
        "status": status,
        "gradle_exit_code": code,
        "gradle_error": gradle_error,
        "actual": _pairs(actual),
        "missing": _pairs(missing),
        "unexpected": _pairs(unexpected),
        "case_failures": failures,
        "issues": issues,
        "xml_sha256": xml_hashes,
        "coverage_sha256": coverage_hashes,
        "raw_sha256": raw,
        "gradle_log_sha256": raw.get(log.name),
        "installed_sample": installed,
    }
    _write(capture_path, receipt)
    if interrupt is not None:
        raise interrupt
    return receipt
