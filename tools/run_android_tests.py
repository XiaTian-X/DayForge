"""Physical verification: full gate, explicit classes, or selected fixed shards.

Only scoped mode accepts a class selector. No external filters, retries, parallel
devices, caller-selected per-case deadlines, or host Android tests.
Reports from prior runs are moved aside, never accepted as current evidence.
Selected shards produce partial evidence only, never full-gate completion.
"""

import contextlib
import fcntl
import hashlib
import json
import os
import re
import signal
import stat
import subprocess
import sys
import time
import uuid
from pathlib import Path

from tools.check_android_coverage import validate as validate_coverage
from tools.check_android_results import read_cases
from tools import joint_method_timeouts
from tools.check_android_warnings import find_growth, load_budget, parse_warnings
from tools.android_joint_backend import (
    CONFIG_PHASE_ARGUMENT, CONFIG_PHASE_CASES, CONFIG_PHASE_GROUPS, DIRECT_SENDER_PHASE_CASES, JOINT_CLASS, backend_for_cases,
    config_phase_shard,
)

SHARDS = 3
SHARD_TIMEOUT_SECONDS = 10800
BUILD_TIMEOUT_SECONDS = 1200
BUILD_MAX_TIMEOUT_SECONDS = 3600
TARGETED_TIMEOUT_SECONDS = 2700
TARGETED_MAX_TIMEOUT_SECONDS = 10800
TARGET = "com.dayforge.testbed"
TEST_PACKAGE = TARGET + ".test"
COMPONENT = TEST_PACKAGE + "/com.dayforge.HiltTestRunner"
RESULTS = "outputs/androidTest-results/connected/deviceTest"
COVERAGE_INPUT = "outputs/code_coverage/deviceTestAndroidTest/connected"
COVERAGE_REPORT = "reports/coverage/androidTest/deviceTest/connected"


def build_timeout_seconds(value: str | None) -> int:
    """Whole build command only; freeze before device access, independently of test deadlines."""
    if value is None:
        return BUILD_TIMEOUT_SECONDS
    if not re.fullmatch(r"[1-9][0-9]{3}", value):
        raise ValueError("DAYFORGE_BUILD_TIMEOUT_SECONDS must be an integer from 1200 to 3600")
    seconds = int(value)
    if not BUILD_TIMEOUT_SECONDS <= seconds <= BUILD_MAX_TIMEOUT_SECONDS:
        raise ValueError("DAYFORGE_BUILD_TIMEOUT_SECONDS must be an integer from 1200 to 3600")
    return seconds


def targeted_timeout_seconds(value: str | None) -> int:
    """Whole targeted command budget only; resolve before device access/build and freeze it."""
    if value is None:
        return TARGETED_TIMEOUT_SECONDS
    if not re.fullmatch(r"[1-9][0-9]{3,4}", value):
        raise ValueError("DAYFORGE_TARGETED_TIMEOUT_SECONDS must be an integer from 2700 to 10800")
    seconds = int(value)
    if not TARGETED_TIMEOUT_SECONDS <= seconds <= TARGETED_MAX_TIMEOUT_SECONDS:
        raise ValueError("DAYFORGE_TARGETED_TIMEOUT_SECONDS must be an integer from 2700 to 10800")
    return seconds


def selected_classes(names: list[str] | tuple[str, ...]) -> tuple[str, ...]:
    if not 1 <= len(names) <= 64 or len(set(names)) != len(names):
        raise ValueError("Select 1..64 distinct qualified test classes")
    for name in names:
        if len(name) > 256 or not re.fullmatch(
            r"com\.dayforge\.(?:[A-Za-z_][A-Za-z_0-9]*\.)*[A-Za-z_][A-Za-z_0-9]*(?:\$[A-Za-z_][A-Za-z_0-9]*)*",
            name,
        ):
            raise ValueError("Only explicit DayForge test classes are accepted")
    return tuple(sorted(names))


def selected_shards(indices: tuple[int, ...]) -> tuple[int, ...]:
    if (
        not 1 <= len(indices) < SHARDS
        or len(set(indices)) != len(indices)
        or any(type(index) is not int or not 0 <= index < SHARDS for index in indices)
    ):
        raise ValueError("Select one or two distinct fixed shard indices (0, 1, 2)")
    return tuple(sorted(indices))


def parse_arguments(
    arguments: list[str],
) -> tuple[bool, tuple[str, ...], tuple[int, ...]]:
    if not arguments:
        return False, (), ()
    if arguments == ["--build-only"]:
        return True, (), ()
    if arguments[0] == "--classes":
        return False, selected_classes(arguments[1:]), ()
    if arguments[0] == "--shards" and all(
        value in ("0", "1", "2") for value in arguments[1:]
    ):
        return False, (), selected_shards(tuple(map(int, arguments[1:])))
    raise ValueError("Use --build-only, --classes CLASS ... or --shards INDEX ...")


def discover(output: str) -> set[tuple[str, str]]:
    """Require complete paired log-only runner events, including parameterized names."""
    bundle = {}
    started = None
    cases = set()
    total = None
    final = []
    for line in output.splitlines():
        if line.startswith("INSTRUMENTATION_STATUS: "):
            key, separator, value = line[24:].partition("=")
            if separator and key in ("class", "test", "current", "numtests"):
                if key in bundle:
                    raise ValueError("Duplicate discovery event field")
                bundle[key] = value
        elif line.startswith("INSTRUMENTATION_STATUS_CODE: "):
            code = int(line.partition(": ")[2])
            identity = (bundle["class"], bundle["test"])
            current, declared = int(bundle["current"]), int(bundle["numtests"])
            if not all(value.strip() for value in identity) or declared <= 0:
                raise ValueError("Empty discovery identity or count")
            if total is not None and total != declared:
                raise ValueError("Discovery count changed")
            total = declared
            if code == 1 and started is None:
                if current != len(cases) + 1 or identity in cases:
                    raise ValueError("Duplicate or out-of-order discovery")
                started = identity
            elif code == 0 and identity == started and current == len(cases) + 1:
                cases.add(identity)
                started = None
            else:
                raise ValueError("Incomplete, skipped or failed discovery event")
            bundle = {}
        elif line.startswith("INSTRUMENTATION_CODE: "):
            final.append(int(line.partition(": ")[2]))
    if final != [-1] or bundle or started or not cases or len(cases) != total:
        raise ValueError("Discovery did not finish the complete nonempty suite")
    return cases


def digest(path: Path) -> str:
    if path.is_symlink() or not path.is_file() or path.stat().st_size == 0:
        raise ValueError(f"Missing, empty or linked artifact: {path}")
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def validate_shards(expected: set[tuple[str, str]], directories: list[Path]) -> int:
    if len(directories) != SHARDS or not expected:
        raise ValueError("All fixed shards and full discovery are required")
    actual = set()
    for directory in directories:
        cases, errors = read_cases(directory)
        if errors:
            raise ValueError("; ".join(errors))
        if actual & cases:
            raise ValueError("A testcase occurred in multiple shards")
        actual.update(cases)
    if actual != expected:
        raise ValueError(
            f"Discovery mismatch: {len(expected - actual)} missing, {len(actual - expected)} unexpected"
        )
    return len(actual)


def check_global_arguments(repo: Path) -> None:
    # A log-only actual run can otherwise look like passing tests. Reject external
    # argument injection; explicit runner arguments below are the only allowed ones.
    text = "\n".join(key + "=" + value for key, value in os.environ.items())
    for path in (
        repo / "android/gradle.properties",
        Path(os.environ.get("GRADLE_USER_HOME", str(Path.home() / ".gradle")))
        / "gradle.properties",
    ):
        if path.exists():
            text += "\n" + "\n".join(
                line
                for line in path.read_text().splitlines()
                if not line.lstrip().startswith(("#", "!"))
            )
    if "android.testInstrumentationRunnerArguments" in text:
        raise ValueError(
            "External instrumentation arguments are not allowed by the verification gate"
        )


@contextlib.contextmanager
def verification_lock():
    # Stable across worktrees and devices; never unlink a lock inode still in use.
    path = Path("/tmp") / f"dayforge-android-verification-{os.getuid()}.lock"
    fd = os.open(path, os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600)
    try:
        info = os.fstat(fd)
        if (
            not stat.S_ISREG(info.st_mode)
            or info.st_uid != os.getuid()
            or info.st_nlink != 1
            or info.st_mode & 0o022
        ):
            raise ValueError("Unsafe Android verification lock")
        try:
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError as error:
            raise ValueError(
                "Another DayForge Android build/device run is active"
            ) from error
        yield
    finally:
        os.close(fd)


def command(
    argv: list[str], cwd: Path, log: Path, timeout: int, echo: bool = True, *, capture_owner: bool = False
) -> None:
    """Bound the owned process; cancellation waits for termination before returning."""
    with (
        log.open("x", encoding="utf-8") as output,
        log.open(encoding="utf-8", errors="replace") as reader,
    ):
        process = subprocess.Popen(
            argv,
            cwd=cwd,
            stdout=output,
            stderr=subprocess.STDOUT,
            start_new_session=True,
        )
        try:
            if capture_owner:
                from tools.companion_full_recovery import record_owner
                record_owner(log, process)
            deadline = time.monotonic() + timeout
            while True:
                try:
                    code = process.wait(
                        timeout=min(1, max(0.001, deadline - time.monotonic()))
                    )
                except subprocess.TimeoutExpired:
                    code = None
                chunk = reader.read()
                if echo:
                    print(chunk, end="", flush=True)
                if code is not None:
                    if code:
                        raise ValueError(f"Command failed ({code}); see {log}")
                    return
                if time.monotonic() >= deadline:
                    raise ValueError(f"Command exceeded {timeout}s; see {log}")
        finally:
            if process.poll() is None:
                try:
                    os.killpg(process.pid, signal.SIGTERM)
                except ProcessLookupError:
                    pass
                try:
                    process.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    try:
                        os.killpg(process.pid, signal.SIGKILL)
                    except ProcessLookupError:
                        pass
                    process.wait(timeout=10)


class Gate:
    required_full_cases = CONFIG_PHASE_CASES | DIRECT_SENDER_PHASE_CASES

    def __init__(self, repo: Path, *, build_timeout: int | None = None,
                 existing_run_id: str | None = None):
        self.build_timeout_seconds = build_timeout_seconds(
            os.environ.get("DAYFORGE_BUILD_TIMEOUT_SECONDS")
            if build_timeout is None else str(build_timeout)
        )
        self.targeted_timeout_seconds = targeted_timeout_seconds(
            os.environ.get("DAYFORGE_TARGETED_TIMEOUT_SECONDS")
        )
        self.repo = repo
        self.android = repo / "android"
        self.build = self.android / "app/build"
        if existing_run_id is not None and not re.fullmatch(r"[0-9a-f]{32}", existing_run_id):
            raise ValueError("Invalid physical report identity")
        self.run = self.build / "reports/dayforge-device" / (existing_run_id or uuid.uuid4().hex)
        for parent in (self.run.parent, *self.run.parents):
            if parent.is_symlink():
                raise ValueError("Linked verification output root")
            if parent == repo:
                break
        if existing_run_id is None:
            self.run.mkdir(parents=True, exist_ok=False)
        elif self.run.is_symlink() or not self.run.is_dir():
            raise ValueError("Existing physical report directory required")
        self.logs = []
        self.serial = os.environ.get("ANDROID_SERIAL", "")
        sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
        self.adb = str(Path(sdk) / "platform-tools/adb") if sdk else "adb"
        self.owned_device = False
        self.evidence = None

    def execute(self, name: str, argv: list[str], timeout: int = 120) -> Path:
        log = self.run / (name + ".log")
        self.logs.append(log)
        if getattr(self, "capture_companion_owners", False) and re.fullmatch(r"shard-[012]", name):
            command(argv, self.android, log, timeout, echo=True, capture_owner=True)
        else:
            command(argv, self.android, log, timeout, echo=name != "discovery")
        return log

    def adb_command(self, name: str, *args: str, timeout: int = 120) -> Path:
        if not self.serial:
            raise ValueError("Physical-device serial required")
        return self.execute(name, [self.adb, "-s", self.serial, *args], timeout)

    def rotate(self, relative: str, name: str) -> Path:
        path = self.build / relative
        # Only these fixed generated roots may be moved, never arbitrary input paths.
        if relative not in (RESULTS, COVERAGE_INPUT, COVERAGE_REPORT):
            raise ValueError("Unknown generated artifact root")
        for parent in (path, *path.parents):
            if parent == self.repo:
                break
            if parent.is_symlink():
                raise ValueError("Linked generated artifact root")
        target = self.run / name
        if path.exists():
            if not path.is_dir():
                raise ValueError("Generated artifact root is not a directory")
            path.rename(target)
        return target

    def apks(self) -> list[Path]:
        paths = []
        for relative, application in (
            ("outputs/apk/deviceTest", TARGET),
            ("outputs/apk/androidTest/deviceTest", TEST_PACKAGE),
        ):
            directory = self.build / relative
            metadata = json.loads((directory / "output-metadata.json").read_text())
            elements = metadata["elements"]
            if metadata["applicationId"] != application or len(elements) != 1:
                raise ValueError("Only the isolated testbed APKs may be installed")
            name = elements[0]["outputFile"]
            if Path(name).name != name or not name.endswith(".apk"):
                raise ValueError("Invalid APK output name")
            path = directory / name
            digest(path)
            paths.append(path)
        return paths

    def run_gate(
        self,
        build_only: bool = False,
        classes: tuple[str, ...] = (),
        shards: tuple[int, ...] = (),
    ) -> None:
        if sum(map(bool, (build_only, classes, shards))) > 1:
            raise ValueError(
                "Build-only, classes and selected shards are separate modes"
            )
        if classes:
            classes = selected_classes(classes)
        if shards:
            shards = selected_shards(shards)
        check_global_arguments(self.repo)
        build_tasks = [
            "lintDebug", "assembleDebug", "assembleDeviceTest", "assembleDeviceTestAndroidTest",
        ]
        mode = "build_only" if build_only else "full"
        if classes:
            mode = "targeted"
        elif shards:
            mode = "selected_shards"
        # This is a declared budget, not success evidence; retain it even if build fails.
        (self.run / "build-budget.json").write_text(json.dumps({
            "format": 1,
            "scope": "build",
            "mode": mode,
            "selected_classes": list(classes),
            "selected_shards": list(shards),
            "command_timeout_seconds": self.build_timeout_seconds,
            "tasks": build_tasks,
        }, indent=2) + "\n")
        self.execute(
            "build", ["./gradlew", "--no-daemon", *build_tasks], self.build_timeout_seconds,
        )
        self.check_warnings()
        if build_only:
            self.check_warnings()
            print("Android build/static checks passed; physical-device tests NOT RUN.")
            return
        self.rotate(RESULTS, "prior-results")
        self.rotate(COVERAGE_INPUT, "prior-coverage-input")
        self.rotate(COVERAGE_REPORT, "prior-coverage-report")
        apks = self.apks()
        hashes = [digest(path) for path in apks]
        self.owned_device = True
        self.cleanup(prefix="initial")
        for index, path in enumerate(apks):
            self.adb_command(f"install-{index}", "install", "-r", str(path))
        log = self.adb_command(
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
            *(["-e", "class", ",".join(classes)] if classes else []),
            COMPONENT,
            timeout=150,
        )
        expected = discover(log.read_text())
        found_classes = {cls for cls, _ in expected}
        has_phases = bool(found_classes.intersection(CONFIG_PHASE_GROUPS))
        for cls, (members, _, _) in CONFIG_PHASE_GROUPS.items():
            if (cls in classes or cls in found_classes) and {case for case in expected if case[0] == cls} != members:
                raise ValueError(f"Configuration phase discovery is incomplete: {cls}")
        if not classes and not self.required_full_cases <= expected:
            raise ValueError("Full discovery lacks a required configuration phase")
        partitions = self.discover_shards(expected, phase_probe=bool(classes)) if shards or has_phases else {}
        selected = (
            set().union(*(partitions[index][0] for index in shards))
            if shards
            else expected
        )
        if hashes != [digest(path) for path in apks]:
            raise ValueError("APKs changed during discovery")
        self.cleanup(prefix="discovery")
        with backend_for_cases(self, selected) as arguments:
            self.joint_arguments = arguments
            self.run_discovered(
                classes, expected, apks, hashes, log, shards, partitions
            )

    def discover_shards(self, expected, *, phase_probe=False):
        # The targeted phase probe includes Joint5 solely in log-only discovery so
        # empty non-owner slices still provide paired instrumentation events.
        probed_classes = [cls for cls in CONFIG_PHASE_GROUPS if any(case[0] == cls for case in expected)]
        scope = (["-e", "class", ",".join([*probed_classes, JOINT_CLASS])] if phase_probe else [])
        # Ask the installed runner for its own partitioning; do not reimplement
        # its hash, trust old XML, or guess which methods are in an omitted shard.
        partitions, found = {}, set()
        for index in range(SHARDS):
            log = self.adb_command(
                f"partition-{index}",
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
                "-e",
                "numShards",
                str(SHARDS),
                "-e",
                "shardIndex",
                str(index),
                *scope,
                COMPONENT,
                timeout=150,
            )
            cases = discover(log.read_text())
            outside = (any(cls not in {*probed_classes, JOINT_CLASS} for cls, _ in cases)
                       if phase_probe else not cases <= expected)
            if found & cases or outside:
                raise ValueError(
                    "Shard discovery overlaps or contains unexpected cases"
                )
            partitions[index] = (cases, log)
            found.update(cases)
        if not phase_probe and (found != expected or not self.required_full_cases <= found):
            raise ValueError("Shard discovery does not cover full discovery")
        bare = {i: cases for i, (cases, _) in partitions.items()}
        for cls, (members, _, filename) in CONFIG_PHASE_GROUPS.items():
            required = cls in probed_classes if phase_probe else members <= self.required_full_cases
            owner = config_phase_shard(bare, required=required, phase_class=cls)
            if owner is not None:
                record = {
                    "class": cls, "methods": sorted(name for _, name in members), "owner_shard": owner,
                    "partition_logs_sha256": {log.name: digest(log) for _, log in partitions.values()},
                }
                (self.run / filename).write_text(json.dumps(record, indent=2) + "\n")
        return partitions

    def run_discovered(
        self, classes, expected, apks, hashes, log, shards=(), partitions=None
    ):
        if classes:
            if {name for name, _ in expected} != set(classes):
                raise ValueError(
                    "Scoped discovery must find every selected class and no others"
                )
            self.run_targeted(classes, expected, apks, hashes, log)
            return
        if shards:
            print(
                f"Selected fixed shards {shards} of {SHARDS}; NOT the full gate.",
                flush=True,
            )
        else:
            print(
                f"Discovered {len(expected)} cases; running {SHARDS} fixed sequential shards.",
                flush=True,
            )
        reports, inputs = [], []
        for index in shards or range(SHARDS):
            self.execute(
                f"shard-{index}",
                [
                    "./gradlew",
                    "--no-daemon",
                    "connectedDeviceTestAndroidTest",
                    "-Pdayforge.deviceTestScope=full",
                    f"-Pandroid.testInstrumentationRunnerArguments.numShards={SHARDS}",
                    f"-Pandroid.testInstrumentationRunnerArguments.shardIndex={index}",
                    "-Pandroid.testInstrumentationRunnerArguments.log=false",
                    "-Pandroid.testInstrumentationRunnerArguments.timeout_msec=150000",
                    *(arg for arg in self.joint_arguments if arg != CONFIG_PHASE_ARGUMENT or
                      CONFIG_PHASE_CASES <= partitions[index][0]),
                ],
                SHARD_TIMEOUT_SECONDS,
            )
            if hashes != [digest(path) for path in apks]:
                raise ValueError("APKs changed during verification")
            reports.append(self.rotate(RESULTS, f"shard-{index}-results"))
            cases, errors = read_cases(reports[-1])
            if errors or not cases or not cases <= expected:
                raise ValueError("; ".join(errors) or "Empty shard")
            if partitions and cases != partitions[index][0]:
                raise ValueError("Selected shard discovered/executed identity mismatch")
            source = self.rotate(COVERAGE_INPUT, f"shard-{index}-coverage")
            files = sorted(source.rglob("*.ec"))
            if len(files) != 1:
                raise ValueError(
                    "Exactly one physical-device coverage file is required per shard"
                )
            digest(files[0])
            inputs.append(files[0])
            print(
                f"Shard {index + 1}/{SHARDS}: {len(cases)} completed cases.", flush=True
            )
        if shards:
            self.check_warnings()
            self.evidence = {
                "format": 1,
                "status": "partial_complete",
                "scope": "selected_shards",
                "selected_shards": list(shards),
                "unexecuted_shards": sorted(set(range(SHARDS)) - set(shards)),
                "num_shards": SHARDS,
                "cases": sum(len(partitions[index][0]) for index in shards),
                "apk_sha256": hashes,
                "discovery_sha256": digest(log),
                "discovered_cases": sorted(expected),
                "partitions": {
                    str(index): {
                        "cases": sorted(cases),
                        "discovery_sha256": digest(proof),
                    }
                    for index, (cases, proof) in partitions.items()
                },
                "coverage_inputs_sha256": [digest(path) for path in inputs],
                "coverage_calibration": "not_run_partial_scope",
                "test_reports_sha256": [
                    {
                        str(path.relative_to(self.run)): digest(path)
                        for path in directory.glob("TEST-*.xml")
                    }
                    for directory in reports
                ],
            }
            return
        count = validate_shards(expected, reports)
        destination = self.build / COVERAGE_INPUT
        destination.mkdir(parents=True, exist_ok=False)
        for index, source in enumerate(inputs):
            # The locked AGP reads all files recursively from CODE_COVERAGE. All
            # fresh shard files must reach the existing report task; no new plugin.
            (destination / f"shard-{index}.ec").write_bytes(source.read_bytes())
        self.execute(
            "coverage",
            [
                "./gradlew",
                "--no-daemon",
                "createDeviceTestCoverageReport",
                "-x",
                "connectedDeviceTestAndroidTest",
            ],
            300,
        )
        errors = validate_coverage(self.build / COVERAGE_REPORT / "report.xml")
        if errors:
            raise ValueError("; ".join(errors))
        if hashes != [digest(path) for path in apks]:
            raise ValueError("APKs changed during coverage reporting")
        self.check_warnings()
        self.evidence = {
            "format": 1,
            "status": "complete",
            "shards": SHARDS,
            "cases": count,
            "apk_sha256": hashes,
            "discovery_sha256": digest(log),
            "coverage_inputs_sha256": [digest(path) for path in inputs],
            "coverage_report_sha256": digest(
                self.build / COVERAGE_REPORT / "report.xml"
            ),
            "test_reports_sha256": [
                {
                    str(path.relative_to(self.run)): digest(path)
                    for path in directory.glob("TEST-*.xml")
                }
                for directory in reports
            ],
            "discovered_cases": sorted(expected),
        }

    def run_targeted(
        self,
        classes: tuple[str, ...],
        expected: set[tuple[str, str]],
        apks: list[Path],
        hashes: list[str],
        discovery_log: Path,
    ) -> None:
        print(
            f"Scoped physical run: {len(expected)} cases in {len(classes)} explicit classes; "
            f"whole-command budget {self.targeted_timeout_seconds}s; NOT the full gate.",
            flush=True,
        )
        argv = [
            "./gradlew",
            "--no-daemon",
            "connectedDeviceTestAndroidTest",
            "-Pdayforge.deviceTestScope=targeted",
            f"-Pdayforge.targetedTimeoutSeconds={self.targeted_timeout_seconds}",
            "-Pandroid.testInstrumentationRunnerArguments.log=false",
            "-Pandroid.testInstrumentationRunnerArguments.timeout_msec=150000",
            "-Pandroid.testInstrumentationRunnerArguments.class="
            + ",".join(classes),
            *self.joint_arguments,
        ]
        joint_budget = {}
        if JOINT_CLASS in classes:
            selected = {method for cls, method in expected if cls == JOINT_CLASS}
            policy = joint_method_timeouts.frozen_source_timeouts(self.repo)
            if selected != policy.keys():
                raise ValueError("Complete RealBackendJointTest discovery required")
            method_timeouts = joint_method_timeouts.apk_timeouts(apks[1], policy)
            runner_arg = "-Pandroid.testInstrumentationRunnerArguments.timeout_msec="
            if [arg for arg in argv if arg.startswith(runner_arg)] != [runner_arg + "150000"]:
                raise ValueError("Ordinary JUnit runner timeout changed")
            joint_budget = {"joint_method_timeouts_ms": method_timeouts}
        # Write before execution so a failed/timed-out run retains its actual declared budget.
        (self.run / "targeted-budget.json").write_text(json.dumps({
            "format": 1,
            "scope": "targeted",
            "selected_classes": list(classes),
            "command_timeout_seconds": self.targeted_timeout_seconds,
            "gradle_timeout_seconds": self.targeted_timeout_seconds,
            "case_timeout_msec": 150000,
            **joint_budget,
            "build_timeout_seconds": self.build_timeout_seconds,
        }, indent=2) + "\n")
        self.execute(
            "targeted", argv,
            self.targeted_timeout_seconds,
        )
        if hashes != [digest(path) for path in apks]:
            raise ValueError("APKs changed during scoped verification")
        reports = self.rotate(RESULTS, "targeted-results")
        actual, errors = read_cases(reports)
        if errors or actual != expected:
            raise ValueError(
                "; ".join(errors) or "Scoped discovered/executed identity mismatch"
            )
        source = self.rotate(COVERAGE_INPUT, "targeted-coverage")
        inputs = sorted(source.rglob("*.ec"))
        if len(inputs) != 1:
            raise ValueError("Exactly one fresh scoped coverage input is required")
        self.check_warnings()
        self.evidence = {
            "format": 1,
            "status": "targeted_complete",
            "scope": "targeted",
            **joint_budget,
            "command_timeout_seconds": self.targeted_timeout_seconds,
            "selected_classes": list(classes),
            "cases": len(actual),
            "apk_sha256": hashes,
            "discovery_sha256": digest(discovery_log),
            "coverage_inputs_sha256": [digest(inputs[0])],
            "coverage_calibration": "not_run_targeted_scope",
            "test_reports_sha256": {
                str(path.relative_to(self.run)): digest(path)
                for path in reports.glob("TEST-*.xml")
            },
            "discovered_cases": sorted(expected),
        }

    def finish(self) -> None:
        if self.evidence is not None:
            if self.evidence.get("scope") == "selected_shards":
                (self.run / "partial.json").write_text(
                    json.dumps(self.evidence, indent=2) + "\n"
                )
                print(
                    f"Selected shards passed: {self.evidence['cases']} cases; "
                    f"full-suite gate NOT RUN. Evidence: {self.run}"
                )
                return
            targeted = self.evidence.get("scope") == "targeted"
            (self.run / ("targeted.json" if targeted else "complete.json")).write_text(
                json.dumps(self.evidence, indent=2) + "\n"
            )
            if targeted:
                print(
                    f"Scoped physical checks passed: {self.evidence['cases']} cases; full-suite gate NOT RUN. Evidence: {self.run}"
                )
                return
            print(
                f"Full physical Android gate passed: {self.evidence['cases']} cases, all {SHARDS} shards and coverage. Evidence: {self.run}"
            )

    def check_warnings(self) -> None:
        combined = self.run / "compiler.log"
        combined.write_text(
            "\n".join(log.read_text(errors="replace") for log in self.logs)
        )
        budget = load_budget(self.repo / "android/compiler-warning-budget.json")
        # Evaluate each invocation independently; recompiling the same source in
        # a second invocation must not inflate an existing per-build budget.
        for log in self.logs:
            growth = find_growth(
                parse_warnings(log.read_text(errors="replace").splitlines()), budget
            )
            if growth:
                raise ValueError(
                    f"Android compiler/resource warning budget exceeded: {growth}"
                )

    def cleanup(self, prefix: str = "final") -> None:
        if self.owned_device:
            # Only the two testbed package identities, after the process has joined.
            errors = []
            try:
                self.adb_command(
                    prefix + "-stop-testbed", "shell", "am", "force-stop", TARGET
                )
            except (OSError, ValueError) as error:
                errors.append(str(error))
            for name, package in (("tests", TEST_PACKAGE), ("testbed", TARGET)):
                try:
                    listing = (
                        self.adb_command(
                            prefix + "-packages-" + name,
                            "shell",
                            "pm",
                            "list",
                            "packages",
                            package,
                        )
                        .read_text()
                        .splitlines()
                    )
                    if any(not line.startswith("package:") for line in listing):
                        raise ValueError("Cannot confirm testbed package cleanup state")
                    if "package:" + package in listing:
                        self.adb_command(
                            prefix + "-uninstall-" + name, "uninstall", package
                        )
                except (OSError, ValueError) as error:
                    errors.append(str(error))
            if errors:
                raise ValueError("Testbed cleanup failed: " + "; ".join(errors))


def main() -> int:
    try:
        build_only, classes, shards = parse_arguments(sys.argv[1:])
        targeted_timeout_seconds(os.environ.get("DAYFORGE_TARGETED_TIMEOUT_SECONDS"))
        build_budget = build_timeout_seconds(os.environ.get("DAYFORGE_BUILD_TIMEOUT_SECONDS"))
    except ValueError as error:
        print(
            f"{error}\nUsage: python -m tools.run_android_tests [--build-only | --classes CLASS ... | --shards INDEX ...]",
            file=sys.stderr,
        )
        return 2
    gate = None

    def interrupt(_signum, _frame):
        raise KeyboardInterrupt

    previous = signal.signal(signal.SIGTERM, interrupt)
    try:
        with verification_lock():
            if not build_only:
                os.environ["ANDROID_SERIAL"] = subprocess.check_output(
                    [sys.executable, "-m", "tools.check_android_device"],
                    text=True,
                    timeout=30,
                ).strip()
            gate = Gate(Path(__file__).resolve().parents[1], build_timeout=build_budget)
            try:
                gate.run_gate(build_only=build_only, classes=classes, shards=shards)
            except BaseException as primary:
                try:
                    gate.cleanup()
                except (OSError, ValueError, KeyError, KeyboardInterrupt) as cleanup:
                    primary.add_note(f"Testbed cleanup also failed: {cleanup}")
                raise
            else:
                gate.cleanup()
            gate.finish()
        return 0
    except (
        OSError,
        ValueError,
        KeyError,
        subprocess.SubprocessError,
        KeyboardInterrupt,
    ) as error:
        print(
            f"Android gate failed: {error}. Evidence: {gate.run if gate else 'not started'}",
            file=sys.stderr,
        )
        for note in getattr(error, "__notes__", ()):
            print(note, file=sys.stderr)
        return 1
    finally:
        signal.signal(signal.SIGTERM, previous)


if __name__ == "__main__":
    raise SystemExit(main())
