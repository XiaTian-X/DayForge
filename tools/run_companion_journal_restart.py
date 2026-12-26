"""Run one admitted journal, timer, reading or repeated-count journey on a physical testbed."""
import argparse
import hashlib
import json
import re
import signal
import subprocess
import time
import uuid

from tools.companion_journal_admission import (
    CONTINUITY, DRIVER, JOURNAL, PACKAGES, PHASES, P4_DRIVERS, PRESSURE, PRESSURE_DRIVER,
    READING, ROOT, admit, physical, sources,
)
from tools.companion_continuity_evidence import CONTINUITY_PHASES, READING_FRAMES, validate_continuity, validate_reading
from tools.companion_pressure_evidence import validate_pressure
from tools.companion_k60_permission import prepare_popup
from tools.companion_full_recovery import RecoveryUnsafe
from tools.companion_full_shards import _installed, is_k60_serial
from tools.run_android_tests import Gate, digest, verification_lock
from tools.run_bound_count_upgrade import UpgradeHost
from tools.run_command_process_gates import (
    EXPECTED_ABORT_SECONDS, PER_PHASE_HOST_SECONDS, TARGET, TEST, ReplicaHost,
    require, require_admitted_image, save, validate_prepare_output,
)
from tools.run_companion_switch_restart import assert_absent, sample_pids

COMPONENT = TEST + "/" + DRIVER
HEX = re.compile(r"[0-9a-f]{64}")
STATES = (
    # Actor, A's generation, A's qualified days, newest-first eligibility (None means no album read).
    ((None, 0, 1, None), (None, 0, 1, [True])),
    (("PANDA", 1, 0, None), ("PANDA", 1, 0, [True, True])),
    ((None, 1, 0, [False, False]), (None, 1, 0, [False, False])),
    (("PANDA", 1, 0, [True, False]), None),
)


def unique(pairs):
    require(len(dict(pairs)) == len(pairs), "Duplicate receipt key")
    return dict(pairs)


def validate_state(state, expected):
    actor, generation, days, album = expected
    require(set(state) == {"queue", "facts", "wear", "actor", "mode", "round", "days", "album", "selection"},
            "Missing or unexpected journal state")
    require(state["actor"] == actor and state["mode"] == ("FULL" if actor else "OFF")
            and type(state["round"]) is int and state["round"] == generation
            and type(state["days"]) is int and state["days"] == days, "Wrong mode or current challenge")
    require(state["album"] == album and (album is None or all(type(v) is bool for v in state["album"])),
            "Wrong corrected or confirmed rounds")
    require(all(HEX.fullmatch(state[k]) for k in ("facts", "queue", "selection")), "Missing business witnesses")
    if actor and (album is None or album == [True, True]):
        require(isinstance(state["wear"], str) and HEX.fullmatch(state["wear"]), "Explicit leaf missing")
    else:
        require(state["wear"] is None, "Unexpected automatic dressing")


def validate_step(raw, run, nonce, pid, previous):
    step = json.loads(raw, object_pairs_hook=unique)
    i = len(previous)
    pids = [entry["pid"] for entry, _ in previous]
    require(step["run"] == run and step["nonce"] == nonce and step["phase"] == PHASES[i]
            and type(step["pid"]) is int and step["pid"] == pid and pid not in pids
            and step["prior_pids"] == pids and all(type(p) is int for p in step["prior_pids"])
            and step["previous_sha256"] == (previous[-1][1] if previous else None),
            "Wrong run, process or receipt chain")
    require(HEX.fullmatch(step["identity"]) and str(uuid.UUID(step["a"])) == step["a"], "No original identity")
    if i:
        prior = previous[-1][0]
        require(step["identity"] == prior["identity"] and step["a"] == prior["a"]
                and str(uuid.UUID(step["b"])) == step["b"] and step["a"] != step["b"]
                and (i == 1 or step["b"] == prior["b"]), "Account, replica or original fact changed")
        validate_state(step["before"], STATES[i - 1][1])
        cold = dict(step["before"], album=prior["after"]["album"])
        require(cold == prior["after"], "Cold read changed facts, pending operations or selection")
        require(all(step["before"][k] != step["after"][k] for k in ("facts", "queue")),
                "Business changes missing")
    else:
        require(step["b"] is None and step["before"] is None, "Unexpected previous state")
    validate_state(step["after"], STATES[i][0])
    require(all(step[k] is (True if i == 2 else None) for k in ("extra_retained", "leaf_retained")),
            "No evidence of qualification checks after successive undos")
    require(step["manual_rewear"] is (True if i == 3 else None), "Missing explicit dressing after recovery")
    return step, hashlib.sha256(raw).hexdigest()


def interruption(output, sent):
    require(all(key not in output for key in ("df_journal", "df_continuity", "df_long_reading", "df_pressure")),
            "Driver reached a terminal before interruption")
    validate_prepare_output(output, after_signal=sent)
    if sent:
        messages = [line for line in output.splitlines() if line.startswith("INSTRUMENTATION_RESULT: shortMsg=")]
        require(len(messages) == 1 and messages[0] in {
                    "INSTRUMENTATION_RESULT: shortMsg=Process crashed.",
                    "INSTRUMENTATION_RESULT: shortMsg=Process killed."}
                and [line for line in output.splitlines() if line.startswith("INSTRUMENTATION_CODE:")] ==
                ["INSTRUMENTATION_CODE: 0"], "Missing system interruption terminal")


def terminal(output, receipt, key="df_journal"):
    prefix = f"INSTRUMENTATION_RESULT: {key}="
    lines = output.splitlines()
    require([line[len(prefix):].encode() for line in lines if line.startswith(prefix)] == [receipt]
            and sum(line.startswith("INSTRUMENTATION_RESULT: df_") for line in lines) == 1
            and [line for line in lines if line.startswith("INSTRUMENTATION_CODE:")] == ["INSTRUMENTATION_CODE: -1"]
            and not any(k in output for k in (key + "_error", "INSTRUMENTATION_FAILED",
                                              "INSTRUMENTATION_ABORTED", "shortMsg=", "FAILURES!!!")),
            "Missing exact private and instrumentation terminal agreement")


class JournalHost(ReplicaHost):
    phases = PHASES
    component = COMPONENT
    folder = "p3-journal"
    bundle_key = "df_journal"
    validate = staticmethod(validate_step)
    seconds = PER_PHASE_HOST_SECONDS
    receipt_stem = None
    receipt_limit = 16_384
    final_status = "RECOVERED"

    def pids(self):
        return set(sample_pids(self))

    def wait_final(self, proc, run, nonce, pid, directory, start):
        require(proc.wait(timeout=self.remaining(self.seconds)) == 0, "Terminal transport failed")

    def read(self, run, phase, suffix):
        require(str(uuid.UUID(run)) == run and phase in self.phases and suffix in ("json", "left"), "Unexpected path")
        stem = self.receipt_stem or phase
        filename = f"no_backup/{self.folder}/{run}/{stem}.{suffix}"
        proc = self.call("shell", "run-as", TARGET, "cat", filename, check=False)
        if proc.returncode:
            require(proc.returncode == 1 and not proc.stdout and b"No such file or directory" in proc.stderr,
                    "Cannot establish absence of a phase witness")
            return None
        require(not proc.stderr and len(proc.stdout) <= self.receipt_limit, "Untrusted or oversized witness")
        return proc.stdout

    first_install = None

    def image(self, directory, name, expected):
        try:
            actual = self.installed_image()
            save(directory / (name + "-installed.json"), actual)
            require_admitted_image(actual, expected)
            if self.first_install is None:
                self.first_install = actual
            require(actual == self.first_install, "Application installation changed during the journey")
        except Exception as error:
            raise RecoveryUnsafe("Cannot verify the same two installed packages") from error

    def step(self, run, nonce, previous, expected):
        phase = self.phases[len(previous)]
        directory = self.output / phase
        directory.mkdir()
        log = directory / "instrumentation.txt"
        self.stage_deadline = min(self.deadline, time.monotonic() + self.seconds)
        require(not self.pids(), "Unexpected running target before launch")
        self.image(directory, "before", expected)
        self.verify_history(run, previous)
        require(self.read(run, phase, "json") is None and self.read(run, phase, "left") is None, "Stale checkpoint")
        args = ["shell", "am", "instrument", "-w", "-r", "-e", "run", run, "-e", "nonce", nonce,
                "-e", "phase", phase, self.component]
        save(directory / "command.json", args)
        with log.open("xb") as stream:
            start = time.monotonic()
            proc = self.running = subprocess.Popen(self.adb + args, stdin=subprocess.DEVNULL,
                                                   stdout=stream, stderr=subprocess.STDOUT)
            pid = self.fresh_pid(proc, {item["pid"] for item, _ in previous})
            save(directory / "observed.json", {"pid": pid, "package": TARGET})
            final = phase == self.phases[-1]
            if final:
                self.wait_final(proc, run, nonce, pid, directory, start)
            while (raw := self.read(run, phase, "json")) is None:
                require(not final and proc.poll() is None, "Phase ended without a checkpoint")
                self.pause(2)
            (directory / "receipt.json").write_bytes(raw)
            record = self.validate(raw, run, nonce, pid, previous)
            self.image(directory, "after", expected)
            require(self.read(run, phase, "left") is None, "Checkpoint was abandoned")
            if final:
                terminal(log.read_text(), raw, self.bundle_key)
                self.check_output(run, record[0], directory)
            else:
                require(self.component in (COMPONENT, ContinuityHost.component),
                        "Only the recovery drivers may interrupt the original process")
                self.verify_history(run, previous + [record])
                interruption(log.read_text(), False)
                self.exact_pid(pid)
                require(proc.poll() is None, "Host lost the live checkpoint")
                self.call("shell", "run-as", TARGET, "kill", "-9", str(pid))
                self.stage_deadline = min(self.stage_deadline, time.monotonic() + EXPECTED_ABORT_SECONDS)
                require(proc.wait(timeout=self.remaining(EXPECTED_ABORT_SECONDS)) == 0,
                        "Lost instrumentation transport during interruption")
                require(not self.pids(), "Target survived or restarted before the next phase")
                interruption(log.read_text(), True)
                self.verify_history(run, previous + [record])
            self.running = None
        save(directory / "evidence.json", {
            "status": self.final_status if final else "EXPECTED_INTERRUPTION_NOT_JUNIT_PASS",
            "signal": None if final else "run-as SIGKILL", "pid": pid, "instrumentation_exit": proc.returncode,
            "receipt_sha256": record[1], "instrumentation_sha256": digest(log),
        })
        self.remaining()
        self.stage_deadline = None
        return record

    def check_output(self, run, record, directory):
        require(record["phase"] == self.phases[-1], "Missing terminal phase")

    def verify_history(self, run, previous):
        for index, (item, stamp) in enumerate(previous):
            phase = self.phases[index]
            if phase != "reading":
                require(item["phase"] == phase, "Unexpected checkpoint order")
            raw = self.read(run, phase, "json")
            require(raw and hashlib.sha256(raw).hexdigest() == stamp and self.read(run, phase, "left") is None,
                    "Marker changed or original checkpoint was abandoned")


class ContinuityHost(JournalHost):
    phases = CONTINUITY_PHASES
    component = TEST + "/" + P4_DRIVERS["continuity"]
    folder = "p4-continuity"
    bundle_key = "df_continuity"
    validate = staticmethod(validate_continuity)


class SingleProcessHost(JournalHost):
    receipt_stem = "result"
    minimum_seconds = 0

    def wait_final(self, proc, run, nonce, pid, directory, start):
        samples = []
        last = -1
        while proc.poll() is None:
            try:
                proc.wait(timeout=self.remaining(10 if last < 100_000 else 30))
            except subprocess.TimeoutExpired:
                if proc.poll() is not None:
                    break
                self.exact_pid(pid)
                raw = self.call("shell", "run-as", TARGET, "cat",
                                f"no_backup/{self.folder}/{run}/progress.json").stdout
                value = json.loads(raw, object_pairs_hook=unique)
                elapsed = value["elapsed_ms"]
                require((value["run"], value["nonce"], value["pid"]) == (run, nonce, pid)
                        and type(value["pid"]) is int and type(elapsed) is int
                        and 0 <= elapsed <= self.device_limit_ms and elapsed >= last,
                        "Journey progress changed source or regressed")
                if elapsed != last:
                    last = elapsed
                    samples.append(value)
                    print(self.phases[0].capitalize(), value["stage"], elapsed, "ms", flush=True)
                    save(directory / "progress.json", samples)
        took = time.monotonic() - start
        require(proc.returncode == 0 and samples and took >= self.minimum_seconds, "Incomplete physical duration")
        save(directory / "elapsed.json", {"elapsed_seconds": took, "pid": pid})


class ReadingHost(SingleProcessHost):
    phases = ("reading",)
    component = TEST + "/" + P4_DRIVERS["reading"]
    folder = "p4-reading"
    bundle_key = "df_long_reading"
    validate = staticmethod(validate_reading)
    seconds = 2100
    device_limit_ms = 1_980_000
    minimum_seconds = 1500

    def check_output(self, run, record, directory):
        wall = json.loads((directory / "elapsed.json").read_bytes())
        require(wall["pid"] == record["pid"] and
                wall["elapsed_seconds"] * 1000 >= record["active_ms"] + record["paused_ms"],
                "Host duration does not cover active and paused intervals")
        for name in READING_FRAMES:
            image = self.call("exec-out", "run-as", TARGET, "cat",
                              f"no_backup/{self.folder}/{run}/{name}.png").stdout
            require(image.startswith(b"\x89PNG\r\n\x1a\n") and image[12:16] == b"IHDR"
                    and image[-8:-4] == b"IEND" and len(image) >= 45 and
                    hashlib.sha256(image).hexdigest() == record["frames"][name],
                    "Unbound or incomplete companion frame")
            (directory / (name + ".png")).write_bytes(image)


class PressureHost(SingleProcessHost):
    phases = ("add",)
    component = TEST + "/" + PRESSURE_DRIVER
    folder = "p4-pressure"
    bundle_key = "df_pressure"
    seconds = 1560  # Plus the 240-second installation and verification reserve.
    device_limit_ms = 1_500_000
    receipt_limit = 65_536
    final_status = "COMPLETED"

    def validate(self, raw, run, nonce, pid, previous):
        record = json.loads(raw, object_pairs_hook=unique)
        phase, = self.phases
        require(not previous and record["run"] == run and record["nonce"] == nonce
                and type(record["pid"]) is int and record["pid"] == pid and record["phase"] == phase
                and record["cleaned"] is True and type(record["elapsed_ms"]) is int
                and 0 < record["elapsed_ms"] <= self.device_limit_ms, "Invalid repeated-count terminal")
        validate_pressure(phase, record)
        return record, hashlib.sha256(raw).hexdigest()

    def check_output(self, run, record, directory):
        wall = json.loads((directory / "elapsed.json").read_bytes())
        samples = json.loads((directory / "progress.json").read_bytes())
        require(wall["pid"] == record["pid"] and
                wall["elapsed_seconds"] * 1000 >= record["elapsed_ms"] >= samples[-1]["elapsed_ms"],
                "Repeated-count duration disagrees with host or progress")


class UnknownPressureHost(PressureHost):
    phases = ("unknown",)


HOSTS = {"journal": JournalHost, "continuity": ContinuityHost, "reading": ReadingHost, "rehearsal": ReadingHost,
         "pressure-add": PressureHost, "pressure-unknown": UnknownPressureHost}


def selected_host(admission, group):
    driver = HOSTS[group]
    allowed = {JOURNAL: ("journal",), CONTINUITY: ("journal", "continuity", "reading"), READING: ("rehearsal",),
               PRESSURE: ("pressure-add", "pressure-unknown")}
    require(group in allowed.get(admission["format"], ()), "Admission cannot authorize the requested journey")
    if group != "journal":
        require(admission["groups"][group] == list(driver.phases), "P4 phase list changed")
    return driver


def check_partial_install(gate, acquired):
    """Never clean an unknown replacement after the installer cancelled or lost transport."""
    try:
        for package in PACKAGES:
            lines = gate.adb_command("partial-" + package, "shell", "pm", "list", "packages", package)
            entries = lines.read_text().splitlines()
            require(all(item.startswith("package:") for item in entries), "Cannot establish installation state")
            if "package:" + package not in entries:
                continue
            require(package in acquired, "Package appeared without a successful install")
            original = acquired[package]
            current = _installed(gate, "partial", [original["sha256"]], packages=(package,))
            require(current[package] == original, "Partial installation was replaced")
    except Exception as error:
        raise RecoveryUnsafe("Cannot identify the partially installed pair") from error


def prepare_permission(gate, host, source, expected, group, status):
    # The owner's wait is independent even on cancellation or timeout.
    started = time.monotonic()
    try:
        prepare_popup(gate, "permission", source / "archive" / (TARGET + ".apk"),
                      [expected[p][0] for p in PACKAGES], 1800, {"scope": group})
    except RecoveryUnsafe:
        gate.owned_device = False
        status["cleanup"] = "ownership_unverified"
        raise
    finally:
        status["permission_seconds"] = time.monotonic() - started
        host.deadline += status["permission_seconds"]


def verify_cleanup_image(host, directory, expected):
    # Once the journey has ended, allow only an ownership check, even on timeout.
    deadline, stage = host.deadline, host.stage_deadline
    try:
        host.deadline, host.stage_deadline = time.monotonic() + 60, None
        host.image(directory, "cleanup", expected)
    finally:
        host.deadline, host.stage_deadline = deadline, stage


def execute(ordinary, pin, group="journal"):
    require(re.fullmatch("[a-f0-9]{32}", ordinary), "Expected ordinary report ID")
    with verification_lock():
        serial = physical()
        gate = Gate(ROOT)
        source = gate.run.parent / ordinary
        require(source.resolve() == source and source.is_dir(), "Invalid report directory")
        admission = admit(source, pin, serial)
        driver = selected_host(admission, group)
        print(group, "process evidence", gate.run, flush=True)
        run, nonce = str(uuid.uuid4()), str(uuid.uuid4())
        records = []
        expected = {p: [admission["packages"][p]["sha256"]] for p in PACKAGES}
        total = len(driver.phases) * driver.seconds + 240
        status = {"group": group, "format": admission["format"], "run": run, "nonce": nonce, "admission": pin, "ordinary": ordinary, "phases": list(driver.phases),
                  "total_seconds": total, "stage_seconds": driver.seconds, "junit": False,
                  "records": records, "passed": False, "cleanup": "not_acquired"}
        host = driver(gate.adb, serial, gate.run, total)
        acquired = {}
        try:
            assert_absent(gate, "initial")
            gate.owned_device = True
            status["cleanup"] = "pending"
            for package in PACKAGES:
                path = source / "archive" / (package + ".apk")
                require(digest(path) == expected[package][0], "APK changed")
                log = gate.adb_command("install-" + package, "install", "-t", str(path), timeout=host.remaining(120))
                require("Success" in log.read_text().splitlines(), "Install rejected")
                acquired.update(_installed(gate, "acquired", expected[package], packages=(package,)))
            host.first_install = {package: [acquired[package]] for package in PACKAGES}
            host.image(gate.run, "initial", expected)
            if group != "journal" and is_k60_serial(serial):
                # A fresh installation cannot inherit an ordinary run's permission proof.
                prepare_permission(gate, host, source, expected, group, status)
            UpgradeHost(gate.adb, serial, gate.run, host.remaining(30)).stop_replacement_process()
            listed = host.text("shell", "pm", "list", "instrumentation", TARGET).splitlines()
            for component in (host.component, TEST + "/com.dayforge.HiltTestRunner"):
                require(listed.count(f"instrumentation:{component} (target={TARGET})") == 1, "Missing driver")
            for phase in host.phases:
                frozen = source / "sources.json"
                require(digest(frozen) == admission["sources_sha256"] and
                        json.loads(frozen.read_bytes())["files"] == sources(), "Source drift before stage")
                print("Starting", phase, flush=True)
                status["attempt"] = phase
                records.append(host.step(run, nonce, records, expected))
            host.verify_history(run, records)
            host.image(gate.run, "terminal", expected)
            require(admit(source, pin, serial) == admission, "Frozen inputs changed")
            host.remaining()
            status["passed"] = True
        except BaseException as failure:
            if isinstance(failure, RecoveryUnsafe):
                gate.owned_device = False
                status["cleanup"] = "ownership_unverified"
            status["status"] = "FAILED_PRESERVED"
            status["error"] = str(failure)
            phase = status.get("attempt")
            if phase is not None and gate.owned_device:
                try:
                    host.stage_deadline = None
                    for suffix in ("json", "left"):
                        data = host.read(run, phase, suffix)
                        if data is not None:
                            (gate.run / f"failure-{phase}.{suffix}").write_bytes(data)
                except Exception as capture_error:
                    failure.add_note(str(capture_error))
                    status["capture_error"] = str(capture_error)
            raise
        finally:
            try:
                host.stop_host_subprocess()
                if gate.owned_device:
                    if host.first_install is not None:
                        verify_cleanup_image(host, gate.run, expected)
                    else:
                        check_partial_install(gate, acquired)
                    gate.cleanup("final")
                    assert_absent(gate, "final")
                    status["cleanup"] = "verified"
            except BaseException as error:
                status["passed"] = False
                if isinstance(error, RecoveryUnsafe):
                    status["cleanup"] = "ownership_unverified"
                status["cleanup_error"] = str(error)
                raise
            finally:
                save(gate.run / (group + "-result.json"), status)
        print(group, "verified phases and cleanup", len(records), flush=True)


def interrupt(_signum, _frame):
    raise KeyboardInterrupt


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ordinary-run", required=True)
    parser.add_argument("--admission-sha256", required=True)
    parser.add_argument("--group", choices=sorted(HOSTS), default="journal")
    options = parser.parse_args()
    signal.signal(signal.SIGTERM, interrupt)
    execute(options.ordinary_run, options.admission_sha256, options.group)
