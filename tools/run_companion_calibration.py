"""Mi 6 companion comparison. Near-release diagnostic, independent of covered android-targeted."""
import json
import os
from pathlib import Path
import signal
import subprocess
import sys

from tools.check_android_results import read_cases
from tools.run_android_tests import (
    Gate, TARGET, TEST_PACKAGE, check_global_arguments, digest, discover, verification_lock,
)

REPO = Path(__file__).resolve().parents[1]
SUITE = "com.dayforge.ui.CompanionCountComparisonTest"
RUNNER = TEST_PACKAGE + "/com.dayforge.RealWorkerCalibrationRunner"
VARIANT = "releaseCalibration"
GRADLE = ["./gradlew", "--no-daemon", "-Pdayforge.calibration=release"]
TRACE = """buffers { size_kb: 16384 fill_policy: RING_BUFFER }
write_into_file: true
file_write_period_ms: 5000
max_file_size_bytes: 134217728
duration_ms: 2700000
data_sources { config { name: "android.surfaceflinger.frametimeline" } }
data_sources { config { name: "linux.ftrace" ftrace_config {
  atrace_categories: "gfx"
  atrace_apps: "com.dayforge.testbed"
} } }
data_sources { config { name: "linux.process_stats" process_stats_config { scan_all_processes_on_start: true } } }
"""


def near_apks(gate):
    apks = []
    for prefix, package in [("apk", TARGET), ("apk/androidTest", TEST_PACKAGE)]:
        root = gate.build / "outputs" / prefix / VARIANT
        metadata = json.loads((root / "output-metadata.json").read_text())
        element, = metadata["elements"]
        name = element["outputFile"]
        if metadata["applicationId"] != package or Path(name).name != name or not name.endswith(".apk"):
            raise ValueError("Unexpected calibration APK identity")
        apks.append(root / name)
    return apks


def collect(gate):
    check_global_arguments(REPO)
    model = gate.adb_command("model", "shell", "getprop", "ro.product.model").read_text().strip()
    if model.lower().replace(" ", "") not in {"mi6", "xiaomimi6"}:
        raise ValueError(f"Mi 6 required for this comparison, found {model!r}")
    budget = {"build_seconds": gate.build_timeout_seconds, "connected_seconds": gate.targeted_timeout_seconds,
              "per_case_ms": 150000, "variant": VARIANT, "class": SUITE, "runner": RUNNER, "device": model}
    (gate.run / "budget.json").write_text(json.dumps(budget, indent=2))
    gate.execute("build", [*GRADLE, "assembleReleaseCalibration", "assembleReleaseCalibrationAndroidTest"],
                 gate.build_timeout_seconds)
    apks = near_apks(gate)
    hashes = [digest(path) for path in apks]
    (gate.run / "apks.json").write_text(json.dumps(dict(zip(map(str, apks), hashes)), indent=2))
    gate.owned_device = True
    gate.cleanup("initial")
    for index, apk in enumerate(apks):
        gate.adb_command(f"install-{index}", "install", "-r", str(apk))
    discovery = gate.adb_command("discovery", "shell", "am", "instrument", "-w", "-r", "-e", "class", SUITE,
                                 "-e", "log", "true", "-e", "dayforge.widgetRefresh", "real", RUNNER, timeout=150)
    expected = discover(discovery.read_text())
    if {cls for cls, _ in expected} != {SUITE} or len(expected) != 4:
        raise ValueError("Expected all four comparison arms on the installed near-release APK")
    gate.cleanup("discovery")

    outputs = gate.build / "outputs"
    artifacts = {"results": outputs / "androidTest-results/connected" / VARIANT,
                 "additional": outputs / "connected_android_test_additional_output" / (VARIANT + "AndroidTest")}
    for category, root in artifacts.items():
        if root.exists():
            root.rename(gate.run / f"prior-{category}")
    key = "df-companion-" + gate.run.name
    remote = f"/data/misc/perfetto-traces/{key}.pftrace"
    trace = gate.run / "comparison.pftrace"
    (gate.run / "config.pbtxt").write_text(TRACE)
    # stdin avoids granting the tracing service access to a shared config file.
    with (gate.run / "trace-start.log").open("x") as log:
        subprocess.run([gate.adb, "-s", gate.serial, "shell", "perfetto", "--txt", "-c", "-", "-o", remote,
                        f"--detach={key}"], input=TRACE, text=True, stdout=log, stderr=subprocess.STDOUT,
                       check=True, timeout=30)
    try:
        gate.execute("connected", [*GRADLE, "connectedReleaseCalibrationAndroidTest",
                     "-Pdayforge.deviceTestScope=targeted",
                     f"-Pdayforge.targetedTimeoutSeconds={gate.targeted_timeout_seconds}",
                     "-Pandroid.testInstrumentationRunnerArguments.dayforge.widgetRefresh=real",
                     "-Pandroid.testInstrumentationRunnerArguments.log=false",
                     "-Pandroid.testInstrumentationRunnerArguments.timeout_msec=150000",
                     f"-Pandroid.testInstrumentationRunnerArguments.class={SUITE}"], gate.targeted_timeout_seconds)
    finally:
        try:
            gate.adb_command("trace-stop", "shell", "perfetto", f"--attach={key}", "--stop")
            gate.adb_command("trace-pull", "pull", remote, str(trace))
            digest(trace)
            gate.adb_command("trace-clean", "shell", "rm", remote)
        finally:
            for category, root in artifacts.items():
                if root.exists():
                    root.rename(gate.run / category)
    actual, errors = read_cases(gate.run / "results")
    if errors or actual != expected or hashes != [digest(path) for path in apks]:
        raise ValueError("; ".join(errors) or "Near-release discovery, XML or APK mismatch")
    samples = [json.loads(path.read_text()) for path in (gate.run / "additional").rglob("observation.json")]
    if sorted(sample["arm"] for sample in samples) != ["COMPACT", "FULL", "LEGACY", "OFF"] or any(
        sample["ended_stage"] != "terminal_oracles_returned" or sample["cleanup_error"] is not None
        or sample["build_type"] != VARIANT or sample["widget_mode"] != "real" for sample in samples
    ):
        raise ValueError("Missing or incomplete near-release observations")


def main():
    def interrupt(_signal, _frame):
        raise KeyboardInterrupt
    signal.signal(signal.SIGTERM, interrupt)
    with verification_lock():
        os.environ["ANDROID_SERIAL"] = subprocess.check_output(
            [sys.executable, "-m", "tools.check_android_device"], text=True, timeout=30).strip()
        gate = Gate(REPO)
        print(f"Near-release evidence: {gate.run}", flush=True)
        try:
            collect(gate)
        finally:
            gate.cleanup()
        print("Four near-release journeys completed. Frame attribution and pixel review are separate.")


if __name__ == "__main__":
    main()
