"""Physical v20 producer -> v21 recovery, using the existing post-T1 process checkpoint."""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import time
import uuid
import zipfile

from tools.check_android_device import select_device
from tools.run_android_tests import verification_lock
from tools.run_command_process_gates import (
    COMPONENT, Host, ORDINARY_TEST_TIMEOUT_MS, TARGET, TEST, require, require_admitted_image, save, sha,
)

CASE = "post_t1_end_pre_return"


class UpgradeHost(Host):
    def stop_replacement_process(self):
        # Package replacement can start a receiver in a target process before instrumentation.
        # Keep its PID out of the recovery witness without clearing the original app dataset.
        self.call("shell", "am", "force-stop", TARGET)
        self.stage_deadline = min(self.deadline, time.monotonic() + 30)
        try:
            while True:
                result = self.call("shell", "pidof", TARGET, check=False)
                if result.returncode == 1 and not result.stdout.strip() and not result.stderr.strip():
                    save(self.output / "replacement-stop.json", {"target": TARGET, "force_stopped": True,
                        "target_pids_before_recovery": []})
                    return
                require(result.returncode == 0 and not result.stderr.strip() and
                        re.fullmatch(rb"[1-9][0-9]*(?: [1-9][0-9]*)*", result.stdout.strip()),
                        "Cannot establish absence of the replaced target process")
                self.pause(0.25)
        finally:
            self.stage_deadline = None

    def begin(self, log, run, case, phase, nonce):
        if phase == "prepare":
            return super().begin(log, run, case, phase, nonce)
        require(self.running is None and case == CASE and phase == "recover", "Unexpected recovery phase")
        handle = log.open("xb")
        try:
            self.running = subprocess.Popen(self.adb + [
                "shell", "am", "instrument", "-w", "-r", "-e", "timeout_msec", str(ORDINARY_TEST_TIMEOUT_MS),
                "-e", "df_command_run", run, "-e", "df_command_case", case, "-e", "df_command_phase", phase,
                "-e", "df_command_nonce", nonce, "-e", "df_bound_upgrade", "20_to_21", COMPONENT,
            ], stdin=subprocess.DEVNULL, stdout=handle, stderr=subprocess.STDOUT)
        except BaseException:
            handle.close()
            raise
        return self.running, handle


def inspect_pair(paths, version, build_tools):
    records = {}
    for path, package in zip(paths, (TARGET, TEST), strict=True):
        path = path.resolve(strict=True)
        badging = subprocess.check_output([build_tools / "aapt", "dump", "badging", path], text=True, timeout=30)
        declared = re.search(r"^package: name='([^']+)'", badging, re.M)
        require(declared and declared.group(1) == package, "Unexpected APK package")
        signing = subprocess.check_output([build_tools / "apksigner", "verify", "--print-certs", path],
                                          text=True, timeout=30)
        signatures = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]{64})$", signing, re.M)
        require(len(signatures) == 1, "Expected a single signing certificate")
        if package == TEST:
            manifest = subprocess.check_output(
                [build_tools / "aapt", "dump", "xmltree", path, "AndroidManifest.xml"], text=True, timeout=30)
            require('"com.dayforge.CountCommandProcessDriver"' in manifest, "Missing COUNT process driver")
            with zipfile.ZipFile(path) as archive:
                versions = [int(match[1]) for name in archive.namelist() if (match := re.fullmatch(
                    r"assets/com\.dayforge\.data\.local\.HabitDatabase/([1-9][0-9]*)\.json", name))]
                require(versions and max(versions) == version, "Unexpected test APK schema generation")
                schema = json.loads(archive.read(f"assets/com.dayforge.data.local.HabitDatabase/{version}.json"))
                expected = {20: "73032af79771976bf5fd94d2715d5119", 21: "36d6886fb19473819c5eebf42c2a9c4f"}
                require(schema["database"]["identityHash"] == expected[version], "Unexpected exported Room identity")
        records[package] = {"path": str(path), "sha256": sha(path), "certificate": signatures[0]}
    return records


def install_pair(host, pair):
    for package in (TARGET, TEST):
        item = pair[package]
        require(sha(Path(item["path"])) == item["sha256"], "APK changed after inspection")
        subprocess.run([*host.adb, "install", "-t", "-r", item["path"]], check=True,
                       stdin=subprocess.DEVNULL, timeout=host.remaining(120))
    expected = {package: [item["sha256"]] for package, item in pair.items()}
    require_admitted_image(host.installed_image(), expected)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--v20", type=Path, nargs=2, required=True, metavar=("APP", "TEST"))
    parser.add_argument("--v21", type=Path, nargs=2, required=True, metavar=("APP", "TEST"))
    parser.add_argument("--build-tools", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    build_tools = args.build_tools.resolve(strict=True)
    adb = str(build_tools.parents[1] / "platform-tools" / "adb")
    old = inspect_pair(args.v20, 20, build_tools)
    new = inspect_pair(args.v21, 21, build_tools)
    require(len({item["certificate"] for pair in (old, new) for item in pair.values()}) == 1,
            "APK replacement requires the original testbed signing certificate")
    require(all(old[p]["sha256"] != new[p]["sha256"] for p in (TARGET, TEST)), "Expected two distinct APK pairs")
    with verification_lock():
        serial = select_device(subprocess.check_output([adb, "devices"], text=True, timeout=20), os.getenv("ANDROID_SERIAL"))
        args.output.mkdir(parents=True, exist_ok=False)
        host = UpgradeHost(adb, serial, args.output, 600)
        for prop in ("ro.kernel.qemu", "ro.boot.qemu"):
            require(host.text("shell", "getprop", prop) != "1", "Physical Android device required")
        run, nonce = str(uuid.uuid4()), uuid.uuid4().hex
        manifest = {"run": run, "nonce": nonce, "serial": serial, "case": CASE, "v20": old, "v21": new,
                    "total_seconds": 600, "phase_seconds": 150, "result": "INCOMPLETE"}
        save(args.output / "input.json", manifest)
        try:
            install_pair(host, old)
            old_pid = host.phase1(run, CASE, nonce, args.output)
            install_pair(host, new)
            host.stop_replacement_process()
            host.phase2(run, CASE, nonce, old_pid, args.output)
            report = (args.output / "recovery-instrumentation.txt").read_text()
            source = re.findall(r"^INSTRUMENTATION_STATUS: df_bound_upgrade_source_hash=([0-9a-f]{64})$", report, re.M)
            retained = re.findall(r"^INSTRUMENTATION_STATUS: df_bound_upgrade_retained_hash=([0-9a-f]{64})$", report, re.M)
            require(len(source) == 1 and source == retained, "Missing or unequal v20 storage comparison")
            require_admitted_image(host.installed_image(), {p: [new[p]["sha256"]] for p in (TARGET, TEST)})
            manifest.update(result="PASSED_BOUND_V20_UPGRADE", source_hash=source[0])
        finally:
            host.stop_host_subprocess()
            save(args.output / "result.json", manifest)
        print(f"Verified signed v20 command recovery: {args.output}", flush=True)


if __name__ == "__main__":
    main()
