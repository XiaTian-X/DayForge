"""Mi 6 cold restarts for the legacy COUNT switch and the account's first explicit OFF."""
import argparse
from concurrent.futures import ThreadPoolExecutor, wait
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import sys
import time
import uuid

from tools.check_android_device import select_device
from tools.run_android_tests import Gate, verification_lock
from tools.run_bound_count_upgrade import UpgradeHost, inspect_pair
from tools.run_command_process_gates import TARGET, TEST, require, require_admitted_image, save, sha


REPO = Path(__file__).resolve().parents[1]
COMPONENT = TEST + "/com.dayforge.CompanionSwitchRestartDriver"
PHASES = ("legacy_prepare", "legacy_recover_account_prepare", "account_recover")
BUILD_SECONDS = 3600
GROUP_SECONDS = 600
PHASE_SECONDS = 150
UI_CAPTURES = (
    {"A-device-on", "A-device-off"},
    {"A-device-reopened-off", "count-A-saved", "B-account-inherited", "B-account-off"},
    {"B-account-reopened-off", "count-B-saved", "C-account-inherited", "count-C-saved"},
)


def git(*args):
    return subprocess.check_output(["git", "-C", REPO, *args], text=True).strip()


def ordinary_proof(run, target, expected):
    # The passed ordinary run contains app and test hashes. Only its app is installed here.
    run = run.resolve(strict=True)
    cert = run / "targeted.json"
    record = json.loads(cert.read_bytes())
    require(re.fullmatch("[a-f0-9]{32}", run.name) and record["status"] == "targeted_complete"
            and record["scope"] == "targeted" and record["cases"] > 0 and len(record["apk_sha256"]) == 2
            and record["apk_sha256"][0] == expected == sha(target), "No matching ordinary application proof")
    require(record["test_reports_sha256"], "Missing original ordinary XML")
    for name, digest in record["test_reports_sha256"].items():
        path = (run / name).resolve(strict=True)
        require(path.is_relative_to(run) and sha(path) == digest, "Original ordinary XML changed")
    return {"certificate": str(cert), "sha256": sha(cert), "apk_sha256": record["apk_sha256"]}


def declared_driver(manifest):
    found = []
    for section in re.split(r"(?m)^\s*E: ", manifest):
        if section.split(maxsplit=1)[:1] != ["instrumentation"]:
            continue
        name = re.search(r'android:name\([^)]*\)="([^"]+)"', section)
        pkg = re.search(r'android:targetPackage\([^)]*\)="([^"]+)"', section)
        processes = re.search(r'android:targetProcesses\([^)]*\)="([^"]+)"', section)
        if name and pkg and processes and name[1] == COMPONENT.split("/")[1]:
            found.append((pkg[1], processes[1]))
    require(found == [(TARGET, TARGET)], "Missing or ambiguous testbed switch restart instrumentation")


def parse_phase(raw, run, phase):
    results, terminal = [], []
    for line in raw.splitlines():
        if line.startswith("INSTRUMENTATION_RESULT: df_companion_off="):
            results.append(json.loads(line.split("=", 1)[1]))
        elif line.startswith("INSTRUMENTATION_CODE: "):
            terminal.append(line.split(": ", 1)[1])
        elif line.startswith(("INSTRUMENTATION_FAILED", "INSTRUMENTATION_ABORTED", "Error:")):
            raise ValueError("Switch instrumentation aborted")
    require(terminal == ["-1"] and len(results) == 1, "Missing exact original instrumentation success")
    value = results[0]
    require(value["run"] == run and value["phase"] == phase and type(value["pid"]) is int and value["pid"] > 0,
            "Wrong source run, phase or Android process")
    return value


def original_receipt(host, directory, raw, run, phase, result):
    # All filenames are fixed by this protocol. Never enumerate app-private storage.
    base = f"no_backup/companion-switch-restart/{run}/"
    def pull(name):
        data = host.call("exec-out", "run-as", TARGET, "cat", base + name).stdout
        with (directory / name).open("xb") as target:
            target.write(data)
        return data

    saved = pull(phase + ".json")
    prefix = "INSTRUMENTATION_RESULT: df_companion_off="
    lines = [line[len(prefix):].encode() for line in raw.splitlines() if line.startswith(prefix)]
    require(lines == [saved], "Private phase receipt differs from its instrumentation result")
    captures = result["ui"]
    require(set(captures) == UI_CAPTURES[PHASES.index(phase)], "Missing a named control or card capture")
    for name, item in captures.items():
        require(item["file"] == name + ".png" and type(item["window"]) is int, "Wrong original window or filename")
        image = pull(name + ".png")
        require(image[:8] == b"\x89PNG\r\n\x1a\n" and image[12:16] == b"IHDR" and image[-8:-4] == b"IEND"
                and len(image) >= 45 and hashlib.sha256(image).hexdigest() == item["sha256"],
                "Captured PNG does not match the named original frame")
        require(struct.unpack(">II", image[16:24]) == (item["width"], item["height"]) and min(item["width"], item["height"]) > 0,
                "Wrong captured frame bounds")
    return {"result": result, "receipt_sha256": hashlib.sha256(saved).hexdigest()}


def role_id(run, role):
    # UUID.nameUUIDFromBytes on the Android fixture uses the nonce and the original role name.
    return str(uuid.UUID(bytes=hashlib.md5(f"{run}/{role}".encode(), usedforsecurity=False).digest(), version=3))


def account_state(run, account, off):
    scope = "/".join(role_id(run, role) for role in (account, "server", "epoch"))
    return {"owner": hashlib.sha256(scope.encode()).hexdigest(), "generation": int(off),
            "selection_generation": 1 if off else None, "mode": "OFF" if off else None,
            "appearance": None, "personality": None, "device_key": True}


def validate_chain(records):
    require(len(records) == len(PHASES), "Expected all three original phases")
    a, b, c = [record["result"] for record in records]
    run = a["run"]
    pids = []
    for i, record in enumerate(records):
        result = record["result"]
        previous = records[i - 1]["receipt_sha256"] if i else None
        require(result["run"] == run and result["phase"] == PHASES[i] and result["pid"] not in pids and
                result["prior_pids"] == pids and result["previous_sha256"] == previous, "Original private receipt or PID chain broke")
        pids.append(result["pid"])
    require(a["account"] == role_id(run, "A") and a["server_epoch_absent"] is True and
            a["device_transitions"] == [False, True, False] and all(type(x) is bool for x in a["device_transitions"]) and
            a["auth_generation"] == b["a_auth_generation"] and b["a_reopened_off"] is True,
            "Legacy account or cold-read device switch differs")
    require(type(b["b_disable_touches"]) is int and b["b_disable_touches"] == 1 and b["b_auth_generation"] == c["b_auth_generation"] != a["auth_generation"],
            "Account B did not preserve its own first explicit OFF")
    for state, account, expected_off in ((b["b_before"], "B", False), (b["b_after"], "B", True),
                                         (c["b_reopened"], "B", True), (c["c_state"], "C", False)):
        require(type(state["generation"]) is int and state["device_key"] is True and
                state == account_state(run, account, expected_off), "Wrong account, generation, slots or device preference")
    original_ids = []
    for count, account in ((b["a_count"], "A"), (c["b_count"], "B"), (c["c_count"], "C")):
        require(count["habit"] == role_id(run, "count-" + account) and count["outcome"] == "SAVED_ADD" and
                count["saved_panda"] is (account == "C") and count["unified_present_in_samples"] is False and count["home_samples"] > 0 and
                count["fact_count"] == count["completion_outbox_count"] == count["original_touches"] == 1,
                "Expected one original saved COUNT and its mode-specific home observation")
        original_ids.append((count["fact"], count["outbox"]))
    require(all(len(set(column)) == 3 and all(isinstance(value, str) and value for value in column)
                for column in zip(*original_ids)), "Repeated or empty original facts or outbox operations")


def save_packages(host, gate, name, expected):
    got = host.installed_image()
    save(gate.run / (name + "-installed.json"), got)
    require_admitted_image(got, expected)


def sample_pids(host):
    proc = host.call("shell", "pidof", TARGET, check=False)
    raw = proc.stdout.strip()
    if proc.returncode == 1 and not proc.stderr and not raw:
        return []
    require(proc.returncode == 0 and not proc.stderr and re.fullmatch(rb"[1-9][0-9]*(?: [1-9][0-9]*)*", raw),
            "Could not identify target testbed processes")
    return list(map(int, raw.split()))


def measure_phase(gate, adb, run, phase, expected, deadline):
    directory = gate.run / phase
    directory.mkdir()
    host = UpgradeHost(adb, gate.serial, directory, max(0, deadline - time.monotonic()))
    # Stop the old process without clearing either installed package or its data.
    host.stop_replacement_process()
    save_packages(host, gate, phase, expected)
    host.stage_deadline = min(deadline, time.monotonic() + PHASE_SECONDS)
    command = ["shell", "am", "instrument", "-w", "-r", "-e", "run", run, "-e", "phase", phase, COMPONENT]
    save(directory / "command.json", {"arguments": command, "phase_seconds": PHASE_SECONDS})
    samples = {}
    try:
        with ThreadPoolExecutor(max_workers=1) as executor:
            proc = executor.submit(gate.adb_command, phase + "-native", *command, timeout=host.remaining(PHASE_SECONDS))
            while not proc.done():
                for pid in sample_pids(host):
                    samples.setdefault(pid, time.monotonic_ns())
                wait([proc], timeout=host.remaining(0.4))
            raw = proc.result()
    finally:
        save(directory / "sampled-pids.json", samples)
        log = gate.run / (phase + "-native.log")
        if log.is_file():
            save(directory / "raw-output.json", {"log": log.name, "sha256": sha(log)})
    host.stage_deadline = None
    text = raw.read_text()
    result = parse_phase(text, run, phase)
    require(result["pid"] in samples, "Instrumentation returned a PID that was never running in the target package")
    return original_receipt(host, directory, text, run, phase, result)


def assert_absent(gate, prefix):
    # adb pidof uses exit 1 for a package without a process.
    for package in (TARGET, TEST):
        packages = gate.adb_command(prefix + "-absent-" + package, "shell", "pm", "list", "packages", package)
        pids = subprocess.run([gate.adb, "-s", gate.serial, "shell", "pidof", package],
                              capture_output=True, timeout=15)
        (gate.run / (prefix + "-pidof-" + package + ".log")).write_bytes(pids.stdout + pids.stderr)
        require(("package:" + package) not in packages.read_text().splitlines() and pids.returncode == 1 and not pids.stdout.strip() and not pids.stderr,
                "The testbed has not released both packages and processes")


def frozen_copy(path, destination):
    digest = sha(path)
    shutil.copyfile(path, destination)
    require(sha(destination) == digest == sha(path), "APK changed while being archived")
    return destination


def execute(options):
    require(git("rev-parse", "HEAD") == options.commit and not git("status", "--porcelain", "--", "android", "tools"),
            "Expected a clean, explicitly selected source revision")
    target = options.target_apk.resolve(strict=True)
    ordinary = ordinary_proof(options.ordinary_run, target, options.target_sha256)
    requested_serial = os.environ.get("ANDROID_SERIAL", "").strip()
    require(requested_serial and not any(c.isspace() for c in requested_serial), "Set ANDROID_SERIAL to the authorized Mi 6")
    production_tree = git("rev-parse", "HEAD:android/app/src/main")
    require(re.fullmatch("[a-f0-9]{40}", options.application_commit) and
            git("rev-parse", options.application_commit + ":android/app/src/main") == production_tree,
            "The supplied application and instrument came from different production source trees")
    with verification_lock():
        gate = Gate(REPO, build_timeout=BUILD_SECONDS)
        print(f"Companion switch restart: {gate.run}", flush=True)
        observed = []
        run = str(uuid.uuid4())
        status = {"run": run, "commit": options.commit, "application_commit": options.application_commit, "production_tree": production_tree,
                  "ordinary": ordinary, "driver": COMPONENT, "phases": list(PHASES), "build_seconds": BUILD_SECONDS,
                  "case_seconds": PHASE_SECONDS, "physical_seconds": GROUP_SECONDS, "results": observed,
                  "passed": False, "device_state": "not_acquired"}
        try:
            gate.run_gate(build_only=True)
            built_app, built_test = gate.apks()
            require(git("rev-parse", "HEAD") == options.commit and
                    not git("status", "--porcelain", "--", "android", "tools"), "Source changed during the build")
            archive = gate.run / "frozen-inputs"
            archive.mkdir()
            selected_app = frozen_copy(target, archive / (TARGET + ".apk"))
            selected_test = frozen_copy(built_test, archive / (TEST + ".apk"))
            sdk = Path(os.environ["ANDROID_HOME"])
            build_tools = sdk / "build-tools" / "36.0.0"
            checked = inspect_pair((selected_app, selected_test), 21, build_tools)
            local = inspect_pair((built_app, selected_test), 21, build_tools)
            require(checked[TARGET]["sha256"] == options.target_sha256 and
                    len({checked[TARGET]["certificate"], checked[TEST]["certificate"], local[TARGET]["certificate"]}) == 1,
                    "The ordinary app and external instrument must share their original signer")
            manifest = subprocess.check_output([build_tools / "aapt", "dump", "xmltree", selected_test, "AndroidManifest.xml"],
                                               text=True, timeout=30)
            declared_driver(manifest)
            local_app = local[TARGET].copy()
            if local_app["sha256"] == options.target_sha256:
                local_app["archive"] = str(selected_app)
            else:
                local_app["archive"] = str(frozen_copy(built_app, archive / "local-build-application.apk"))
            build_hashes = {f: sha(gate.run / f) for f in ("build-budget.json", "build.log", "compiler.log")}
            status.update(apks=checked, local_build_app=local_app, build_sha256=build_hashes)
            save(gate.run / "inputs.json", status.copy())
            devices = gate.execute("physical-device", [gate.adb, "devices"], 20)
            serial = select_device(devices.read_text(), requested_serial)
            require(serial == requested_serial, "The explicitly selected physical device is unavailable")
            gate.serial = serial
            model = gate.adb_command("model", "shell", "getprop", "ro.product.model").read_text().strip()
            require(model == "MI 6", "Unexpected device model")
            status.update(serial=serial, model=model)
            for prop in ("ro.kernel.qemu", "ro.boot.qemu"):
                require(gate.adb_command(prop, "shell", "getprop", prop).read_text().strip() != "1", "Physical device required")
            assert_absent(gate, "initial")
            gate.owned_device = True
            status["device_state"] = "cleanup_unverified"
            host = UpgradeHost(gate.adb, gate.serial, gate.run, GROUP_SECONDS)
            expected = {key: [record["sha256"]] for key, record in checked.items()}
            for package, item in checked.items():
                require(sha(Path(item["path"])) == item["sha256"], "APK digest changed before installation")
                log = gate.adb_command("install-" + package, "install", "-t", "-r", item["path"], timeout=host.remaining(120))
                require("Success" in log.read_text().splitlines(), "Package manager rejected the frozen APK")
            save_packages(host, gate, "initial", expected)
            for phase in PHASES:
                status["last_attempted_phase"] = phase
                observed.append(measure_phase(gate, gate.adb, run, phase, expected, host.deadline))
            validate_chain(observed)
            save_packages(host, gate, "completed", expected)
            status["passed"] = True
        except BaseException as error:
            status["error"] = type(error).__name__ + ": " + str(error)
            raise
        finally:
            try:
                if gate.owned_device:
                    gate.cleanup("final")
                    assert_absent(gate, "final")
                    status["device_state"] = "cleaned"
            except BaseException as error:
                status["passed"] = False
                status["cleanup_error"] = type(error).__name__ + ": " + str(error)
                raise
            finally:
                save(gate.run / "switch-restart-result.json", status)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--target-apk", type=Path, required=True)
    parser.add_argument("--target-sha256", required=True)
    parser.add_argument("--ordinary-run", type=Path, required=True)
    parser.add_argument("--application-commit", required=True)
    parser.add_argument("--commit", required=True)
    options = parser.parse_args()
    execute(options)


if __name__ == "__main__":
    main()
