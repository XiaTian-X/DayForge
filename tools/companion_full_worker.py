"""The authorized physical-device full-run C25 unit. Caller owns verification_lock and allocates a fresh Gate."""
import concurrent.futures
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import uuid
import xml.etree.ElementTree as ET
import zipfile

from tools.companion_full_shards import is_k60_serial
from tools.run_dual_physical_acceptance import suite_device
from tools.check_android_profile_ledger import decode_json, require, xml_outcomes
from tools.run_android_tests import (
    COVERAGE_INPUT, RESULTS, TARGET, TEST_PACKAGE, check_global_arguments, command, digest, discover,
    targeted_timeout_seconds,
)
from tools.run_command_process_gates import Failed, Host, require_admitted_image

SUITE = "com.dayforge.widget.RealWidgetRefreshLifecycleTest"
METHODS = (
    "a_cancellationCannotReleaseHostOrAdmitNextOwnerUntilActualFinallyAndJobExit",
    "b_failedTestBodyStillDrainsItsActualQueuedWorkerAndPreservesOriginalFailure",
    "c_realQueuedSuccessCompletesEveryBodyAndJobBeforeHostCleanup",
)
EXPECTED = {(SUITE, name) for name in METHODS}
SERIAL = "8e5ab60e"
RUNNER = "com.dayforge.RealWorkerCalibrationRunner"
COMPONENT = TEST_PACKAGE + "/" + RUNNER
PACKAGES = (TARGET, TEST_PACKAGE)
ASSETS = ("android", "contracts", "docs/designs/examples")
GRADLE = ["./gradlew", "--no-daemon", "-Pdayforge.calibration=debug-real",
          "-Pdayforge.deviceTestCalibration=coverage-off"]
EVENT = re.compile(r"^(\d\d-\d\d \d\d:\d\d:\d\d\.\d+)\s+(\d+)\s+\d+\s+I TestRunner:\s+"
                   r"(started|finished): (\w+)\(([^)]+)\)$")


def _save(path, value):
    with tempfile.NamedTemporaryFile(mode="w", dir=path.parent, prefix=path.name + ".", delete=False) as output:
        json.dump(value, output, ensure_ascii=False, indent=2)
        output.write("\n")
    Path(output.name).replace(path)


def _load(path):
    require(path.is_file() and not path.is_symlink(), f"Missing or linked C25 record: {path.name}")
    return decode_json(path.read_bytes())


def _git(repo, *args):
    return subprocess.check_output(["git", "-C", repo, *args], text=True, timeout=45).strip()


def _trees(repo):
    return dict(zip(ASSETS, _git(repo, "rev-parse", *["HEAD:" + p for p in ASSETS]).splitlines(), strict=True))


def _source(repo, android_tree):
    trees = _trees(repo)
    require(trees["android"] == android_tree and trees == _trees(Path(__file__).resolve().parents[1]),
            "Worker source or packaged contract/example assets differ from the frozen full run")
    require(not _git(repo, "status", "--porcelain", "--", *ASSETS), "Dirty Worker build inputs")
    return {"commit": _git(repo, "rev-parse", "HEAD"), "trees": trees}


def _binding(run, session_id, android_tree, partitions):
    require(str(uuid.UUID(session_id)) == session_id and re.fullmatch(r"[0-9a-f]{32}", run.name)
            and re.fullmatch(r"[0-9a-f]{40}", android_tree), "Invalid full-run binding")
    require(set(partitions) == {0, 1, 2} and all(isinstance(v, set) and v for v in partitions.values()),
            "Need original ordinary discovery for all three shards")
    found = set()
    mapping = {}
    for index in range(3):
        identities = partitions[index]
        require(not found.intersection(identities), "Duplicate ordinary shard identity")
        found.update(identities)
        for cls, name in identities:
            if cls == SUITE:
                mapping[name] = index
    require(set(mapping) == set(METHODS) and set(mapping.values()) == {0, 1, 2},
            "Original ordinary C25 class or distribution changed")
    raw = json.dumps([sorted(partitions[i]) for i in range(3)], separators=(",", ":")).encode()
    return {"format": 1, "session_id": session_id, "run_id": run.name, "android_tree": android_tree,
            "ordinary_partition_sha256": hashlib.sha256(raw).hexdigest(), "ordinary_shards": mapping}


def _commands(tag, seconds):
    args = {"class": SUITE, "dayforge.widgetRefresh": "real", "dayforge.fullWorkerSession": tag,
            "timeout_msec": "150000", "log": "false"}
    whole = ["shell", "am", "instrument", "-w", "-r"]
    for key, value in args.items():
        if key != "class":
            whole.extend(["-e", key, "true" if key == "log" else value])
    return {"args": args, "discovery": whole + ["-e", "class", SUITE, COMPONENT],
            "whole": whole + [COMPONENT], "build": GRADLE + [
        "assembleDeviceTest", "assembleDeviceTestAndroidTest"], "connected": GRADLE + [
        "connectedDeviceTestAndroidTest", "-Pdayforge.deviceTestScope=targeted",
        f"-Pdayforge.targetedTimeoutSeconds={seconds}",
        *[f"-Pandroid.testInstrumentationRunnerArguments.{k}={v}" for k, v in args.items()]]}


def _comparison(run, partitions):
    specialized = discover((run / "worker-whole-discovery.log").read_text())
    ordinary = set.union(*partitions.values())
    original_classes = {cls for cls, _ in ordinary}
    worker_classes = {cls for cls, _ in specialized}
    return {"ordinary_methods": len(ordinary), "worker_methods": len(specialized),
            "ordinary_classes": len(original_classes), "worker_classes": len(worker_classes),
            "only_ordinary": [list(x) for x in sorted(ordinary - specialized)],
            "only_worker": [list(x) for x in sorted(specialized - ordinary)],
            "classes_only_ordinary": sorted(original_classes - worker_classes),
            "classes_only_worker": sorted(worker_classes - original_classes),
            "c25_methods": sorted(n for cls, n in specialized if cls == SUITE),
            "matches": specialized == ordinary}


def _check_profile(run):
    hashes = {}
    for package in PACKAGES:
        apk = run / (package + ".apk")
        hashes[package] = digest(apk)
        badging = (run / (package + "-badging.log")).read_text()
        manifest = (run / (package + "-manifest.log")).read_text()
        require(badging.startswith(f"package: name='{package}'"), "Wrong C25 APK package")
        if package == TARGET:
            require("application-debuggable" in badging and "androidx.work.WorkManagerInitializer" not in manifest,
                    "Worker target lacks the debug-real initialization overlay")
            with zipfile.ZipFile(apk) as archive:
                dex = [n for n in archive.namelist() if re.fullmatch(r"classes(?:\d+)?\.dex", n)]
                require(dex, "Missing C25 target dex")
                for entry in dex:
                    body = archive.read(entry)
                    require(not any(m in body for m in (b"$jacocoData", b"$jacocoInit", b"Lorg/jacoco/agent/rt/")),
                            "Coverage instrumentation in the C25 target")
        else:
            require(any(block.startswith("instrumentation ") and f'"{RUNNER}"' in block and f'"{TARGET}"' in block
                        for block in re.split(r"(?m)^\s*E: ", manifest)), "Wrong C25 runner declaration")
    require(len(set(hashes.values())) == 2, "Target/test APK identities must differ")
    return hashes


def _events(lines):
    return [match for line in lines if (match := EVENT.fullmatch(line.rstrip()))
            and match[5] == SUITE and match[4] in METHODS]


def _observe(pipe, host, run, expected):
    started = False
    with (run / "live-events.log").open("x") as recorded:
        for line in pipe:
            event = EVENT.fullmatch(line.rstrip())
            if not event or event[5] != SUITE or event[4] not in METHODS:
                continue
            if not started:
                if (event[3], event[4]) != ("started", METHODS[0]):
                    continue
                pid = int(event[2])
                initial = host.pids()
                require(pid in initial, "First actual C25 event is not from a live target PID")
                image = host.installed_image()
                final = host.pids()
                require(pid in final, "Target PID changed during installed-image witness")
                _save(run / "execution-installed.json", {"first_event": event[0], "pid": pid, "installed": image,
                      "pids_before_hash": sorted(initial), "pids_after_hash": sorted(final)})
                require_admitted_image(image, expected)
                started = True
            recorded.write(event[0] + "\n")
            recorded.flush()


def _execute_connected(gate, host, commands, expected):
    run = gate.run
    gate.rotate(RESULTS, "prior-results")
    gate.rotate(COVERAGE_INPUT, "prior-coverage")
    require(not host.pids(), "Discovery target is still running before C25 execution")
    with (run / "observer-stderr.log").open("x") as err, concurrent.futures.ThreadPoolExecutor(1) as pool:
        with subprocess.Popen([gate.adb, "-s", gate.serial, "logcat", "-T", "1", "-v", "threadtime",
                               "TestRunner:I", "*:S"], stdout=subprocess.PIPE, stderr=err, text=True,
                              errors="replace") as observer:
            live = pool.submit(_observe, observer.stdout, host, run, expected)
            try:
                try:
                    gate.execute("connected", commands["connected"], gate.targeted_timeout_seconds)
                    code = 0
                except ValueError as error:
                    failure = re.fullmatch(r"Command failed \((-?\d+)\); see .+", str(error))
                    if not failure:
                        raise
                    code = int(failure[1])
                _save(run / "connected-exit.json", {"exit_code": code})
            finally:
                observer.terminate()
                try:
                    observer.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    observer.kill()
                    observer.wait(timeout=5)
                gate.rotate(RESULTS, "results")
                gate.rotate(COVERAGE_INPUT, "execution-coverage")
            live.result()


def _cleanup(gate):
    completed = False
    try:
        if gate.owned_device:
            gate.cleanup()
            for package in PACKAGES:
                listing = gate.adb_command("absent-" + package, "shell", "pm", "list", "packages", package)
                require(not listing.read_text().strip(), "Isolated package remains after C25")
            completed = True
    finally:
        _save(gate.run / "cleanup.json", {"owned_device": gate.owned_device, "cleanup_completed": completed})


def _device_model(run, expected_serial):
    model = (run / "model.log").read_text().strip()
    if expected_serial == SERIAL:
        require(model.replace(" ", "").lower() == "mi6", "Wrong C25 device model")
    else:
        require(is_k60_serial(expected_serial), "Unapproved C25 serial")
        require(model == "23078RKD5C" and (run / "product-device.log").read_text().strip() == "corot"
                and (run / "sdk.log").read_text().strip() == "36", "Wrong C25 K60 device profile")
    return model


def run_worker(gate, *, session_id, android_tree, partitions, expected_serial=SERIAL):
    """One whole-class attempt. A fully witnessed JUnit failure returns passed=False; no retry."""
    run = gate.run
    binding = _binding(run, session_id, android_tree, partitions)
    if any(run.iterdir()):
        if (run / "c25.json").exists():
            return validate_worker(run, session_id=session_id, android_tree=android_tree, partitions=partitions,
                                   expected_serial=expected_serial)
        # A killed host may have already completed the trial and cleanup. Only replay complete originals.
        record = _record(run, binding, partitions, expected_serial)
        _save(run / "c25.json", record)
        return record
    require((expected_serial == SERIAL or is_k60_serial(expected_serial))
            and gate.serial == expected_serial == os.environ.get("ANDROID_SERIAL"),
            "C25 requires the ordinary session's authorized device")
    check_global_arguments(gate.repo)
    source = _source(gate.repo, android_tree)
    commands = _commands(session_id + "." + run.name, gate.targeted_timeout_seconds)
    _save(run / "binding.json", binding)
    _save(run / "commands.json", commands)
    _save(run / "budgets.json", {"build_seconds": gate.build_timeout_seconds,
                                "connected_seconds": gate.targeted_timeout_seconds, "method_ms": 150000})
    _save(run / "source-before.json", source)
    try:
        gate.adb_command("model", "shell", "getprop", "ro.product.model")
        if expected_serial != SERIAL:
            gate.adb_command("product-device", "shell", "getprop", "ro.product.device")
            gate.adb_command("sdk", "shell", "getprop", "ro.build.version.sdk")
        _device_model(run, expected_serial)
        gate.execute("build", commands["build"], gate.build_timeout_seconds)
        apks = gate.apks()
        sdk = os.environ.get("ANDROID_HOME") or os.environ["ANDROID_SDK_ROOT"]
        aapt = str(Path(sdk) / "build-tools/36.0.0/aapt")
        for package, path in zip(PACKAGES, apks, strict=True):
            shutil.copyfile(path, run / (package + ".apk"))
            gate.execute(package + "-badging", [aapt, "dump", "badging", str(path)])
            gate.execute(package + "-manifest", [aapt, "dump", "xmltree", str(path), "AndroidManifest.xml"])
        hashes = _check_profile(run)
        expected = {p: [h] for p, h in hashes.items()}
        gate.owned_device = True
        gate.cleanup("initial")
        for package in PACKAGES:
            gate.adb_command("install-" + package, "install", "-t", "-r", str(run / (package + ".apk")))
        host = Host(gate.adb, gate.serial, run, gate.targeted_timeout_seconds + 300)
        image = host.installed_image()
        _save(run / "discovery-installed.json", image)
        require_admitted_image(image, expected)
        listing = gate.adb_command("registered-runners", "shell", "pm", "list", "instrumentation", TARGET)
        require(f"instrumentation:{COMPONENT} (target={TARGET})" in listing.read_text().splitlines(),
                "Missing installed C25 runner")
        command([gate.adb, "-s", gate.serial, *commands["whole"]], gate.android,
                run / "worker-whole-discovery.log", 150, echo=False)
        comparison = _comparison(run, partitions)
        _save(run / "whole-suite-comparison.json", comparison)
        require(comparison["c25_methods"] == list(METHODS), "Whole Worker discovery changed the original C25 class")
        log = gate.adb_command("discovery", *commands["discovery"], timeout=150)
        require(discover(log.read_text()) == EXPECTED, "Worker discovery is not the three original methods")
        gate.cleanup("after-discovery")
        _execute_connected(gate, host, commands, expected)
        require(hashes == {p: digest(a) for p, a in zip(PACKAGES, apks, strict=True)}, "C25 build APKs changed")
        _save(run / "source-after.json", _source(gate.repo, android_tree))
    finally:
        _cleanup(gate)
    record = _record(run, binding, partitions, expected_serial)
    _save(run / "c25.json", record)
    return record


def _only(directory, pattern):
    matches = list(directory.rglob(pattern))
    require(len(matches) == 1, f"Expected exactly one original {pattern} in C25 results")
    return matches[0]


def _utp(path, args):
    text = path.read_text(errors="strict")
    for key, value in (("app_package", TARGET), ("test_package", TEST_PACKAGE), ("test_runner_class", RUNNER)):
        require(re.findall(rf'(?m)^\s*{key}: "([^"]+)"$', text) == [value], "Wrong actual C25 UTP runner")
    items = re.findall(r'args_map\s*\{\s*key: "([^"]+)"\s*value: "([^"]+)"\s*\}', text)
    actual = dict(items)
    require(len(items) == len(actual) == text.count("args_map {"), "Ambiguous actual C25 UTP arguments")
    if "additionalTestOutputDir" in actual:
        require(actual.pop("additionalTestOutputDir") == f"/sdcard/Android/media/{TARGET}/additional_test_output",
                "Unexpected C25 output configuration")
    require(actual == args, "Actual C25 runner arguments differ from this session, attempt or profile")


def _record(run, binding, partitions, expected_serial=SERIAL):
    require(not run.is_symlink() and _load(run / "binding.json") == binding, "C25 full-run binding mismatch")
    before = _load(run / "source-before.json")
    require(before == _load(run / "source-after.json") and re.fullmatch(r"[0-9a-f]{40}", before["commit"])
            and set(before["trees"]) == set(ASSETS) and all(re.fullmatch(r"[0-9a-f]{40}", h)
                for h in before["trees"].values()) and before["trees"]["android"] == binding["android_tree"],
            "C25 source or packaged assets changed")
    budgets = _load(run / "budgets.json")
    seconds = targeted_timeout_seconds(str(budgets["connected_seconds"]))
    require(type(budgets["build_seconds"]) is int and 1200 <= budgets["build_seconds"] <= 3600
            and budgets["method_ms"] == 150000, "C25 timeout configuration changed")
    commands = _commands(binding["session_id"] + "." + binding["run_id"], seconds)
    require(commands == _load(run / "commands.json"), "C25 command profile changed")
    model = _device_model(run, expected_serial)
    hashes = _check_profile(run)
    expected = {p: [h] for p, h in hashes.items()}
    live = _load(run / "execution-installed.json")
    try:
        require_admitted_image(_load(run / "discovery-installed.json"), expected)
        require_admitted_image(live["installed"], expected)
    except Failed as error:
        raise ValueError(str(error)) from error
    require(f"instrumentation:{COMPONENT} (target={TARGET})" in (run / "registered-runners.log").read_text().splitlines(),
            "Missing registered C25 runner")
    require(discover((run / "discovery.log").read_text()) == EXPECTED, "Wrong discovered C25 identities")
    comparison = _comparison(run, partitions)
    require(_load(run / "whole-suite-comparison.json") == comparison and comparison["c25_methods"] == list(METHODS),
            "C25 whole-profile discovery differs from its original comparison")
    require(not list((run / "execution-coverage").rglob("*.ec")), "Unexpected C25 coverage execution data")
    require(_load(run / "cleanup.json") == {"owned_device": True, "cleanup_completed": True},
            "C25 final cleanup unproven")
    for package in PACKAGES:
        absent = run / ("absent-" + package + ".log")
        require(not absent.is_symlink() and absent.read_bytes() == b"", "Missing raw C25 package absence")
    root = run / "results"
    xml = _only(root, "TEST-*.xml")
    require(xml.parent == root, "Unexpected nested C25 XML reports")
    pin = {"path": str(xml.relative_to(run)), "sha256": digest(xml)}
    outcomes = xml_outcomes(run, [pin])
    suite = ET.parse(xml).getroot()
    require(list(outcomes) == [(SUITE, n) for n in METHODS], "C25 XML order or complete class mismatch")
    device = suite.findall("./properties/property[@name='device']")
    require(len(device) == 1 and device[0].get("value", "").startswith(model + " - "), "Wrong device in C25 XML")
    utp = _only(root, "utp.0.log")
    _utp(utp, commands["args"])
    proto = _only(root, "test-result.textproto")
    core = proto.read_text()
    suite_devices = re.findall(r'(?m)^test_suite_meta_data\s*\{\s*scheduled_test_case_count: 3\s+device\s*\{\s*id: "([^"]+)"', core)
    require(suite_devices == [expected_serial] and core.count("test_suite_meta_data {") == 1,
            "Missing or ambiguous ordinary device serial in original C25 suite")
    device_artifacts = []
    if expected_serial != SERIAL:
        info = _only(root, "device-info.pb")
        require(info.parent == proto.parent == utp.parent == root / device[0].get("value")
                and not info.is_symlink(), "Unbound C25 UTP device info")
        require(suite_device(info.read_bytes()) == (expected_serial, "36")
                and device[0].get("value") == model + " - 16", "Wrong C25 UTP device profile")
        case_blocks = re.findall(r"(?ms)^test_result \{\n(.*?)^\}", core)
        require(len(case_blocks) == len(METHODS)
                and all(re.findall(r'\bdevice\s*\{\s*id: "([^"]+)"', block) == [expected_serial]
                        and re.findall(r'(?m)^\s*test_(?:class|package|method): "([^"]+)"$', block)
                        == [SUITE.split(".")[-1], SUITE.rsplit(".", 1)[0], method]
                        for block, method in zip(case_blocks, METHODS, strict=True)), "Wrong C25 UTP case device or method")
        device_artifacts = ["product-device.log", "sdk.log", str(info.relative_to(run))]
    sequence = _events((run / "live-events.log").read_text().splitlines())
    require([(e[4], e[3]) for e in sequence] == [(n, k) for n in METHODS for k in ("started", "finished")],
            "C25 live ordered a/b/c start/finish evidence missing")
    pid = live["pid"]
    require(type(pid) is int and pid > 0 and all(int(e[2]) == pid for e in sequence)
            and pid in live["pids_before_hash"] and pid in live["pids_after_hash"]
            and live["first_event"] == sequence[0][0], "C25 did not execute in the witnessed single process")
    rows = []
    for index, name in enumerate(METHODS):
        case_log = _only(root, f"logcat-{SUITE}-{name}.txt")
        # UTP can emit adjoining runner messages into the same per-case log on some Android versions.
        events = [e for e in _events(case_log.read_text(errors="replace").splitlines()) if e[4] == name]
        pair = sequence[index * 2:index * 2 + 2]
        require([e[0] for e in events] == [e[0] for e in pair], "Original case log is not the live C25 trial")
        outcome = outcomes[(SUITE, name)]
        rows.append({"class": SUITE, "method": name, "ordinary_shard": binding["ordinary_shards"][name],
                     "state": outcome["state"], "seconds": outcome["seconds"], "failure_sha256": outcome["failure_sha256"],
                     "started": pair[0][1], "finished": pair[1][1], "log": str(case_log.relative_to(run)),
                     "log_sha256": digest(case_log)})
    code = _load(run / "connected-exit.json")["exit_code"]
    require(type(code) is int, "Actual C25 connected exit code missing")
    artifacts = ["binding.json", "source-before.json", "source-after.json", "commands.json", "budgets.json",
                 "discovery-installed.json", "execution-installed.json", "cleanup.json", "connected-exit.json",
                 "whole-suite-comparison.json", "build.log", "connected.log", "registered-runners.log", "live-events.log", "model.log",
                 str(utp.relative_to(run)), str(proto.relative_to(run))]
    artifacts.extend(device_artifacts)
    for package in PACKAGES:
        artifacts += [package + "-badging.log", package + "-manifest.log"]
    return {**binding, "serial": expected_serial, "model": model, "source": before, "apk_sha256": hashes,
            "xml": pin["path"], "xml_sha256": pin["sha256"], "discovery_sha256": digest(run / "discovery.log"),
            "artifacts_sha256": {p: digest(run / p) for p in artifacts}, "cases": rows, "process_ids": [pid],
            "worker_whole_discovery_sha256": digest(run / "worker-whole-discovery.log"),
            "whole_suite_matches": comparison["matches"], "exit_code": code, "cleanup_completed": True,
            "passed": code == 0 and all(r["state"] == "PASS" for r in rows)}


def validate_worker(run: Path, *, session_id, android_tree, partitions, expected_serial=SERIAL):
    """Replay this specific unit's original evidence, without performing any device/Gradle operations."""
    binding = _binding(run, session_id, android_tree, partitions)
    evidence = _record(run, binding, partitions, expected_serial)
    require(_load(run / "c25.json") == evidence, "Sealed C25 result differs from original raw evidence")
    return evidence
