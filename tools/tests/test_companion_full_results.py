"""Host-only synthetic artifacts exercise evidence accounting; no Android or Gradle execution."""

import hashlib
import json
import subprocess
import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path
from unittest.mock import patch

from tools import companion_full_shards as shards
from tools import companion_full_results as audit
from tools import companion_full_warnings as warnings
from tools.android_joint_backend import CONFIG_PHASE_CASES, DIRECT_SENDER_PHASE_CASES, JOINT_CLASS, config_phase_shard
from tools.check_android_coverage import CANARIES
from tools.run_android_tests import (
    COVERAGE_INPUT,
    COVERAGE_REPORT,
    TARGET,
    TEST_PACKAGE,
    Gate,
    digest,
)
from tools.tests.test_android_shards import discovery


def write(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(value if isinstance(value, str) else json.dumps(value))


def xml(path, cases, failed=None):
    root = ET.Element(
        "testsuite",
        tests=str(len(cases)),
        failures=str(int(failed is not None)),
        errors="0",
        skipped="0",
    )
    for cls, method in sorted(cases):
        node = ET.SubElement(root, "testcase", classname=cls, name=method, time="0.05")
        if (cls, method) == failed:
            ET.SubElement(
                node, "failure", type="AssertionError"
            ).text = "original assertion"
    write(path, ET.tostring(root, encoding="unicode"))


def core_suite(serial, rows, suite_status="PASSED"):
    lines = [
        "test_suite_meta_data {",
        f"  scheduled_test_case_count: {len(rows)}",
        "  device {", f'    id: "{serial}"', "  }", "}",
        "test_status: " + suite_status,
    ]
    for (cls, method), status in rows:
        package, name = cls.rsplit(".", 1)
        lines.extend([
            "test_result {", "  test_case {", f'    test_class: "{name}"',
            f'    test_package: "{package}"', f'    test_method: "{method}"',
            "    device {", f'      id: "{serial}"', "    }", "  }",
            "  test_status: " + status, "}",
        ])
    return "\n".join(lines) + "\n"


class FakeGate:
    rotate = Gate.rotate

    def __init__(self, repo):
        self.repo = repo
        self.build = repo / "android/app/build"
        self.run = self.build / "reports/dayforge-device" / ("1" * 32)
        self.run.mkdir(parents=True)
        self.serial = "phone"
        self.seen_inputs = []

    def apks(self):
        return [self.run / f"ordinary-apks/{p}.apk" for p in (TARGET, TEST_PACKAGE)]

    def execute(self, name, argv, timeout):
        assert argv == audit.COVERAGE_COMMAND and timeout == 300
        self.seen_inputs = [
            p.read_bytes() for p in sorted((self.build / COVERAGE_INPUT).glob("*.ec"))
        ]
        coverage = ET.Element("report")
        package = ET.SubElement(coverage, "package")
        for cls in CANARIES:
            ET.SubElement(
                ET.SubElement(package, "class", name=cls),
                "counter",
                type="LINE",
                covered="1",
            )
        write(
            self.build / COVERAGE_REPORT / "report.xml",
            ET.tostring(coverage, encoding="unicode"),
        )
        write(
            self.run / (name + ".log"),
            "> Task :app:createDeviceTestCoverageReport\nBUILD SUCCESSFUL in 3s\n",
        )


class CompanionFullResultsTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        repo = Path(directory.name).resolve()

        def git(*args):
            return subprocess.check_output(
                ["git", "-C", repo, *args], text=True
            ).strip()

        write(repo / warnings.CHECKER, Path(warnings.rules.__file__).read_text())
        write(
            repo / warnings.BUDGET,
            {
                "version": 1,
                "warnings": [
                    {"kind": "kotlin", "message": "fixture warning", "max_count": 1}
                ],
            },
        )
        git("init", "-q")
        git("add", "--", str(warnings.CHECKER), str(warnings.BUDGET))
        git(
            "-c",
            "user.name=Test",
            "-c",
            "user.email=test@example.invalid",
            "-c",
            "commit.gpgsign=false",
            "commit",
            "-qm",
            "frozen rules",
        )
        self.enterContext(patch.object(shards, "MI6_SERIAL", "phone"))
        self.gate = FakeGate(repo)
        self.root = self.gate.run
        worktree = repo / "worker"
        self.worker = (
            worktree / "android/app/build/reports/dayforge-device" / ("2" * 32)
        )
        methods = sorted(audit.C25_METHODS)
        self.parts = {
            i: {
                (JOINT_CLASS if i == 0 else "com.dayforge.fixture.Ordinary", f"one{i}"),
                ("com.dayforge.fixture.Ordinary", f"two{i}"),
                methods[i],
            }
            for i in range(3)
        }
        self.whole = set.union(*self.parts.values())
        self.plan = {
            "format": 1,
            "session_id": "00000000-0000-4000-8000-000000000001",
            "source_commit": git("rev-parse", "HEAD"),
            "android_tree": git("rev-parse", "HEAD:android"),
            "serial": self.gate.serial,
            "shard_seconds": [51300, 57000, 47100],
            "ordinary_method_ms": 150000,
            "session_seconds": sum([51300, 57000, 47100]) + 11700,
            "worker_checkout": str(worktree),
            "worker_run_id": self.worker.name,
        }
        self.plan["source_trees"] = {
            "android": self.plan["android_tree"],
            "tools": git("rev-parse", "HEAD:tools"),
            "contracts": "contracts",
            "docs/designs/examples": "examples",
        }
        write(self.root / "session.json", self.plan)
        records = {}
        for package, path in zip((TARGET, TEST_PACKAGE), self.gate.apks()):
            write(path, package)
            records[package] = {
                "path": str(path.relative_to(self.root)),
                "sha256": digest(path),
                "certificate_sha256": "a" * 64,
            }
        write(
            self.root / "ordinary-apks/manifest.json",
            {
                "run_id": self.root.name,
                "session_id": "00000000-0000-4000-8000-000000000001",
                "android_tree": self.plan["android_tree"],
                "packages": records,
            },
        )
        self.hashes = [digest(p) for p in self.gate.apks()]
        self.plan["ordinary_apk_sha256"] = self.hashes
        write(self.root / "discovery.log", discovery(sorted(self.whole)))
        self.plan["discovery_sha256"] = {
            "discovery.log": digest(self.root / "discovery.log")
        }
        self.plan["ordinary_discovery_sha256"] = {}
        for i, cases in self.parts.items():
            for name, rows, field in [
                (f"partition-{i}.log", cases, "discovery_sha256"),
                (
                    f"ordinary-partition-{i}.log",
                    cases - audit.C25_METHODS,
                    "ordinary_discovery_sha256",
                ),
            ]:
                write(self.root / name, discovery(sorted(rows)))
                self.plan[field][name] = digest(self.root / name)
        write(self.root / "build.log", "BUILD SUCCESSFUL in 9s\n")
        write(
            self.root / "compiler.log", "MI 6\n" + (self.root / "build.log").read_text()
        )
        self.plan["ordinary_build_log_sha256"] = digest(self.root / "build.log")
        write(self.root / "special-plan.json", self.plan)
        xml(self.worker / "results/TEST-phone.xml", audit.C25_METHODS)
        write(self.worker / "worker-whole-discovery.log", discovery(sorted(self.whole)))
        for log in ("build.log", "connected.log"):
            write(self.worker / log, "BUILD SUCCESSFUL in 8s\n")
        self.worker_proof = {
            "session_id": self.plan["session_id"],
            "run_id": self.worker.name,
            "android_tree": self.plan["android_tree"],
            "artifacts_sha256": {
                k: digest(self.worker / k) for k in ("build.log", "connected.log")
            },
            "source": {"trees": self.plan["source_trees"]},
            "passed": True,
            "process_ids": [19],
            "exit_code": 0,
            "cleanup_completed": True,
            "whole_suite_matches": True,
            "worker_whole_discovery_sha256": digest(
                self.worker / "worker-whole-discovery.log"
            ),
        }
        write(self.worker / "c25.json", self.worker_proof)
        # The separate Worker module tests authentic live PID/order evidence; only its return boundary is mocked here.
        self.worker_validator = self.enterContext(
            patch(
                "tools.companion_full_worker.validate_worker",
                return_value=self.worker_proof,
            )
        )
        for name in [
            "final-stop-testbed",
            "final-packages-tests",
            "final-packages-testbed",
            "final-absent-" + TARGET,
            "final-absent-" + TEST_PACKAGE,
        ]:
            write(self.root / (name + ".log"), "")
        write(
            self.root / "final-cleanup.json",
            {
                "format": 1,
                "run_id": self.root.name,
                "session_id": "00000000-0000-4000-8000-000000000001",
                "prefix": "final",
                "cleanup_completed": True,
                "logs_sha256": {
                    p.name: audit.pin(self.root, p, allow_empty=True)["sha256"]
                    for p in self.root.glob("final-*.log")
                },
            },
        )
        for i in self.parts:
            self.shard(i)

    def shard(self, i, *, fail=False, recorded_scope=None, recorded_device=None):
        root = self.root
        prefix = f"shard-{i}"
        k60 = shards.is_k60_serial(self.gate.serial)
        device = recorded_device or ("23078RKD5C - 16" if k60 else "MI 6 - 15")
        expected = self.parts[i] - audit.C25_METHODS
        ids = [list(x) for x in sorted(expected)]
        name = prefix + "-results"
        xmlfile = root / name / "TEST-phone.xml"
        xml(xmlfile, expected, min(expected) if fail else None)
        ec = root / (prefix + "-coverage") / "phone.ec"
        write(ec, f"original EC {i}")
        write(
            root / (prefix + ".log"),
            f"{device} Tests 1/2 completed.\nFinished 2 tests on {device}\nBUILD {'FAILED' if fail else 'SUCCESSFUL'} in 1m\n",
        )
        flags = {
            "numShards": "3",
            "shardIndex": str(i),
            "notClass": audit.C25,
            "timeout_msec": "150000",
            "log": "false",
        }
        command = [
            "./gradlew",
            "--no-daemon",
            "connectedDeviceTestAndroidTest",
            "-Pdayforge.deviceTestScope=" + (recorded_scope or ("k60-full" if k60 else "companion-full")),
            *[
                f"-Pandroid.testInstrumentationRunnerArguments.{k}={v}"
                for k, v in flags.items()
            ],
        ]
        started = {
            "run_id": root.name,
            "shard_index": i,
            "session_id": "00000000-0000-4000-8000-000000000001",
            "android_tree": self.plan["android_tree"],
            "serial": self.gate.serial,
            "expected": ids,
            "apk_sha256": self.hashes,
            "command": command,
            "command_timeout_seconds": self.plan["shard_seconds"][i],
            "gradle_timeout_seconds": self.plan["shard_seconds"][i],
            "case_timeout_msec": 150000,
            "discovery_sha256": self.plan["ordinary_discovery_sha256"][
                f"ordinary-partition-{i}.log"
            ],
            "original_discovery_sha256": self.plan["discovery_sha256"][
                f"partition-{i}.log"
            ],
        }
        write(root / (prefix + "-started.json"), started)
        args = {
            **flags,
            "coverage": "true",
            "coverageFile": f"/data/data/{TARGET}/coverage.ec",
        }
        utp = [
            f'app_package: "{TARGET}"',
            f'test_package: "{TEST_PACKAGE}"',
            'test_runner_class: "com.dayforge.HiltTestRunner"',
        ]
        utp.extend(f'args_map {{ key: "{k}" value: "{v}" }}' for k, v in args.items())
        write(root / name / "phone/utp.0.log", "\n".join(utp))
        proto = root / name / "phone/test-result.textproto"
        if k60:
            rows = [(case, "FAILED" if fail and case == min(expected) else "PASSED")
                    for case in sorted(expected)]
            write(proto, core_suite(self.gate.serial, rows, "FAILED" if fail else "PASSED"))
        else:
            write(proto, f'device {{\n  id: "{self.gate.serial}"\n}}\n')
        if k60:
            serial = self.gate.serial.encode()
            (root / name / "phone/device-info.pb").write_bytes(b"\x0a" + bytes([len(serial)]) + serial + b"\x12\x0236")
        sample = {"progress": f"{device} Tests 1/2 completed.", "pid": "102", "packages": {}}
        for pkg, h in zip((TARGET, TEST_PACKAGE), self.hashes):
            path = f"/data/app/{pkg}/base.apk"
            sample["packages"][pkg] = {"path": path, "sha256": h}
            write(root / f"{prefix}-installed-{pkg}-path.log", "package:" + path)
            write(root / f"{prefix}-installed-{pkg}-sha.log", h + "  " + path)
        for side in ("before", "after"):
            write(root / f"{prefix}-active-{side}.log", "102")
        write(root / (prefix + "-installed.json"), sample)
        receipt = {
            **started,
            "actual": ids,
            "missing": [],
            "unexpected": [],
            "status": "assertion_failed" if fail else "passed",
            "issues": [],
            "gradle_exit_code": int(fail),
            "gradle_log_sha256": digest(root / (prefix + ".log")),
            "xml_sha256": {str(xmlfile.relative_to(root)): digest(xmlfile)},
            "coverage_sha256": {str(ec.relative_to(root)): digest(ec)},
            "installed_sample": sample,
        }
        receipt.update(
            {
                "gradle_error": "Assertion failed" if fail else None,
                "elapsed_seconds": 60.0,
            }
        )
        write(
            root / (prefix + "-gradle-exit.json"),
            {
                k: receipt[k]
                for k in (
                    "run_id",
                    "shard_index",
                    "gradle_exit_code",
                    "gradle_error",
                    "elapsed_seconds",
                    "command_timeout_seconds",
                )
            },
        )
        raw = [
            root / (prefix + s)
            for s in (
                ".log",
                "-started.json",
                "-installed.json",
                "-gradle-exit.json",
                "-active-before.log",
                "-active-after.log",
            )
        ]
        raw.extend(root.glob(prefix + "-installed-*.log"))
        receipt["raw_sha256"] = {p.name: digest(p) for p in raw}
        write(root / (prefix + "-capture.json"), receipt)
        proof = {}
        if i == 0:
            proof["joint_backend"] = {
                "valid": True,
                "active_timer_count": 0,
                "protocol_version": 5,
            }
            write(
                root / (prefix + "-backend/joint-backend/complete.json"),
                proof["joint_backend"],
            )
        write(
            root / (prefix + "-backend/backend-capture.json"),
            {"completed": True, "proof": proof},
        )

    def run_audit(self):
        receipts = [
            json.loads(p.read_text())
            for p in sorted(self.root.glob("shard-*-capture.json"))
        ]
        calibrated = audit.calibrate(self.gate, receipts, self.hashes)
        return audit.finalize(
            self.gate,
            session_id="00000000-0000-4000-8000-000000000001",
            android_tree=self.plan["android_tree"],
            full_discovery=self.whole,
            partitions=self.parts,
            ordinary_receipts=receipts,
            worker_run=self.worker,
            coverage=calibrated,
            cleanup=True,
        )

    def test_frozen_source_catches_entire_phase_class_missing_from_all_discoveries(self):
        self.assert_omitted_frozen_phase_class(audit.CONFIG_PHASE_SOURCE, "All four configuration phases")

    def test_frozen_source_catches_entire_direct_sender_class_missing_from_all_discoveries(self):
        self.assert_omitted_frozen_phase_class(audit.DIRECT_SENDER_PHASE_SOURCE, "All seven direct sender phases",
                                              sorted(name for _, name in DIRECT_SENDER_PHASE_CASES))

    def freeze_phase_class(self, source, names):
        repo = self.gate.repo
        relative = "android/" + source
        methods = [f"    @Test(timeout = 150_000) fun {name}() = selected().execute({i})" for i, name in enumerate(names, 1)]
        write(repo / relative, "\n".join([f"class {Path(source).stem} {{", *methods, "}"]))
        subprocess.run(["git", "-C", repo, "add", "--", relative], check=True)
        subprocess.run(["git", "-C", repo, "-c", "user.name=Test", "-c", "user.email=test@example.invalid",
                        "-c", "commit.gpgsign=false", "commit", "-qm", "add configuration phases"], check=True)
        commit = subprocess.check_output(["git", "-C", repo, "rev-parse", "HEAD"], text=True).strip()
        tree = subprocess.check_output(["git", "-C", repo, "rev-parse", "HEAD:android"], text=True).strip()
        return {"source_commit": commit, "android_tree": tree}

    def assert_omitted_frozen_phase_class(self, source, label, names=()):
        self.plan.update(self.freeze_phase_class(source, names))
        self.plan["source_trees"]["android"] = self.plan["android_tree"]
        write(self.root / "special-plan.json", self.plan)
        report = self.run_audit()
        self.assertFalse(report["passed"])
        self.assertTrue(any(f"Discovery reconciliation: {label}" in issue for issue in report["issues"]))

    def test_frozen_direct_sender_six_and_seven_cannot_be_substituted_or_spliced(self):
        cls, source = audit.DIRECT_SENDER_PHASE_CLASS, audit.DIRECT_SENDER_PHASE_SOURCE
        old_names = ["phase1CreateOriginalGroup", "phase2AcceptDeletionPrerequisites", "phase3VerifyGoalCreates",
                     "phase4VerifyActivityCreates", "phase5VerifyLinkCreates", "phase6ReplayOriginalAckAgainstLaterGroup"]
        old_plan = self.freeze_phase_class(source, old_names)
        new_plan = self.freeze_phase_class(source, sorted(name for _, name in DIRECT_SENDER_PHASE_CASES))
        old = {(cls, name) for name in old_names}
        new = set(DIRECT_SENDER_PHASE_CASES)
        # The checkout now contains seven. Audit the old commit and the new commit independently.
        for plan, own, other in ((old_plan, old, new), (new_plan, new, old)):
            expected, label = audit.frozen_config_phase_members(self.gate.repo, plan, source, cls)
            self.assertEqual(expected, own)
            self.assertEqual(1, audit.phase_members_shard({0: set(), 1: own, 2: set()}, cls, expected, label, required=True))
            one = {sorted(own)[-1]}
            for invalid in ({1: other}, {0: own - one, 1: one}, {1: own - one}, {1: own | other}):
                with self.assertRaisesRegex(ValueError, "one physical shard"):
                    audit.phase_members_shard(invalid, cls, expected, label, required=True)
        with self.assertRaisesRegex(ValueError, "All seven"):
            config_phase_shard({1: old}, required=True, phase_class=cls)

    def test_offline_discovery_rejects_partial_or_split_configuration_phases(self):
        phases = sorted(CONFIG_PHASE_CASES)
        for subsets in ([phases[:-1], [], []], [phases[:1], [], phases[1:]]):
            with self.subTest(subsets=subsets):
                parts = {i: set(subset) for i, subset in enumerate(subsets)}
                with self.assertRaisesRegex(ValueError, "four configuration phases"):
                    config_phase_shard(parts, required=True)
        self.assertEqual(2, config_phase_shard({0: set(), 1: set(), 2: set(phases)}, required=True))

    def test_joint_green_requires_real_partitions_and_only_special_certificate(self):
        report = self.run_audit()
        self.assertTrue(
            report["passed"], [report["issues"], [u["issues"] for u in report["units"]]]
        )
        self.assertEqual(report["summary"]["states"], {"PASS": 9})
        self.assertEqual(
            self.gate.seen_inputs, [f"original EC {i}".encode() for i in range(3)]
        )
        self.assertTrue((self.root / "companion-full-complete.json").is_file())
        self.assertFalse((self.root / "complete.json").exists())
        self.assertFalse(report["is_p1_admission"])
        self.assertEqual(self.run_audit(), report)

    def activate_k60_fixture(self):
        serial = "synthetic-android-k60"
        self.enterContext(patch.object(shards, "K60_SERIAL_SHA256", hashlib.sha256(serial.encode()).hexdigest()))
        self.gate.serial = serial
        properties = {}
        for key, value in (("ro.product.model", "23078RKD5C"), ("ro.product.device", "corot"),
                           ("ro.build.version.sdk", "36")):
            log = self.root / ("device-" + key + ".log")
            write(log, value + "\n")
            properties[key] = {"log": log.name, "sha256": digest(log)}
        self.plan.update(serial=serial, shard_seconds=list(shards.shard_budgets(serial)),
                         session_seconds=shards.session_seconds(serial), physical_identity=properties)
        for filename in ("session.json", "special-plan.json"):
            write(self.root / filename, self.plan)
        for i in self.parts:
            self.shard(i)

    def test_k60_coverage_worker_and_certificate_belong_to_same_device(self):
        self.activate_k60_fixture()
        report = self.run_audit()
        self.assertTrue(report["passed"], [report["issues"], [u["issues"] for u in report["units"]]])
        self.assertEqual(report["status"], "k60_full_passed")
        self.assertEqual(report["scope"], "k60_full_three_shards_and_worker")
        self.assertFalse(report["ordinary_full"])
        self.assertEqual(self.worker_validator.call_args.kwargs["expected_serial"], self.gate.serial)
        self.assertEqual(set(report["physical_identity"]), set(self.plan["physical_identity"]))

    def test_k60_wrong_total_and_mi6_device_info_never_issue_a_certificate(self):
        self.activate_k60_fixture()
        self.plan["session_seconds"] += 1
        write(self.root / "special-plan.json", self.plan)
        info = self.root / "shard-1-results/phone/device-info.pb"
        info.write_bytes(b"\x0a\x05phone\x12\x0235")
        report = self.run_audit()
        self.assertFalse(report["passed"])
        self.assertTrue(any("budgets" in m for m in report["issues"]))
        self.assertTrue(any("K60 shard UTP" in m for m in report["units"][1]["issues"]))
        self.assertFalse((self.root / "companion-full-complete.json").exists())

    def test_k60_refuses_mi6_command_mi6_terminal_and_mixed_utp_identities(self):
        self.activate_k60_fixture()
        self.shard(0, recorded_scope="companion-full")
        self.shard(1, recorded_device="MI 6 - 15")
        proto = self.root / "shard-2-results/phone/test-result.textproto"
        original = proto.read_text()
        source = f'      id: "{self.gate.serial}"'
        self.assertEqual(original.count(source), 2)
        write(proto, original.replace(source, '      id: "synthetic-other-phone"', 1))
        report = self.run_audit()
        self.assertFalse(report["passed"])
        for i, reason in enumerate(("entry point", "finish the full shard", "K60 Core case belongs")):
            self.assertTrue(any(reason in m for m in report["units"][i]["issues"]))
        self.assertFalse((self.root / "companion-full-complete.json").exists())

    def test_k60_native_failure_remains_a_failed_case_after_core_and_xml_agree(self):
        self.activate_k60_fixture()
        self.shard(1, fail=True)
        report = self.run_audit()
        unit = report["units"][1]
        self.assertEqual(report["summary"]["states"], {"PASS": 8, "FAIL": 1})
        self.assertEqual(unit["connected_exit_code"], 1)
        self.assertIn("execution", unit)
        failed = next(row for row in unit["cases"] if row["state"] == "FAIL")
        self.assertTrue(failed["failure_sha256"])
        self.assertFalse((self.root / "companion-full-complete.json").exists())

    def test_k60_core_from_other_shard_or_wrong_status_cannot_certify_green_xml(self):
        self.activate_k60_fixture()
        def proto(index):
            return self.root / f"shard-{index}-results/phone/test-result.textproto"

        write(proto(0), proto(1).read_text())
        write(proto(1), proto(1).read_text().replace("  test_status: PASSED", "  test_status: ERROR", 1))
        write(proto(2), proto(2).read_text().replace("\ntest_status: PASSED", "\ntest_status: ERROR", 1))
        report = self.run_audit()
        for index, reason in enumerate(("unexpected or duplicate", "case outcome differs", "matching terminal")):
            self.assertTrue(any(reason in m.lower() for m in report["units"][index]["issues"]))
        self.assertFalse(report["passed"])
        self.assertFalse((self.root / "companion-full-complete.json").exists())

    def test_k60_core_parameter_names_decode_and_stay_distinct(self):
        serial = "synthetic-android-k60"
        cls = "com.dayforge.fixture.Parameters"
        # Protobuf TextFormat writes the UTF-8 bytes for é as two octal escapes.
        native = [((cls, r"record[0: caf\303\251]"), "PASSED"), ((cls, "record[1]"), "FAILED"),
                  ((cls, "record[2]"), "ERROR"), ((cls, "record[3]"), "IGNORED")]
        states = {(cls, "record[0: café]"): {"state": "PASS"}, (cls, "record[1]"): {"state": "FAIL"},
                  (cls, "record[2]"): {"state": "ERROR"}, (cls, "record[3]"): {"state": "SKIPPED"}}
        text = core_suite(serial, native, "FAILED")
        audit.check_k60_core(text, serial, states)
        for bad in (text.replace("record[1]", "record[2]"), text.replace("record[1]", "record"),
                    text.replace("scheduled_test_case_count: 4", "scheduled_test_case_count: 3")):
            with self.subTest(native=bad), self.assertRaises(ValueError):
                audit.check_k60_core(bad, serial, states)

    def test_k60_ec_rejects_a_foreign_serial_even_when_recorded_bytes_match(self):
        self.activate_k60_fixture()
        path = self.root / "shard-0-capture.json"
        capture = json.loads(path.read_text())
        capture["serial"] = "synthetic-other-phone"
        write(path, capture)
        with self.assertRaisesRegex(ValueError, "EC session/source/device"):
            audit.ordinary_ec(self.root, 0, self.hashes)

    def test_k60_wrong_device_property_rejected_even_when_all_rows_pass(self):
        self.activate_k60_fixture()
        prop = self.plan["physical_identity"]["ro.product.device"]
        write(self.root / prop["log"], "sagit\n")
        report = self.run_audit()
        self.assertFalse(report["passed"])
        self.assertTrue(any("physical model" in m for m in report["issues"]))

    def test_original_red_is_retained_and_all_three_original_ec_still_calibrate(self):
        self.shard(1, fail=True)
        report = self.run_audit()
        self.assertFalse(report["passed"])
        self.assertEqual(report["summary"]["states"], {"PASS": 8, "FAIL": 1})
        case = next(c for c in report["units"][1]["cases"] if c["state"] == "FAIL")
        self.assertTrue(case["failure_sha256"])
        self.assertEqual(report["units"][1]["connected_exit_code"], 1)
        self.assertTrue((self.root / "calibrated-coverage-report/report.xml").is_file())
        self.assertFalse((self.root / "companion-full-complete.json").exists())

    def test_incomplete_shard_cannot_borrow_another_result_or_ec(self):
        (self.root / "shard-1-results/TEST-phone.xml").unlink()
        (self.root / "shard-1-coverage/phone.ec").write_bytes(
            (self.root / "shard-0-coverage/phone.ec").read_bytes()
        )
        report = self.run_audit()
        self.assertFalse(report["passed"])
        self.assertEqual(report["summary"]["states"], {"NOT_REPORTED": 2, "PASS": 7})
        self.assertFalse(self.gate.seen_inputs)
        self.assertFalse((self.root / "companion-full-complete.json").exists())

    def test_all_green_xml_cannot_hide_backend_error_wrong_worker_universe_or_pid(self):
        write(
            self.root / "shard-0-backend/backend-error.json",
            {"error": "server terminal rejected"},
        )
        write(self.root / "shard-1-active-after.log", "103")
        self.worker_proof["whole_suite_matches"] = False
        report = self.run_audit()
        self.assertFalse(report["passed"])
        self.assertEqual(report["summary"]["states"], {"PASS": 9})
        for i in (0, 1, 3):
            self.assertTrue(report["units"][i]["issues"])

    def test_shard_claiming_an_unfiltered_utp_or_omitting_one_cleanup_remains_red(self):
        path = self.root / "shard-2-results/phone/utp.0.log"
        path.write_text(path.read_text().replace('"notClass"', '"class"'))
        (self.root / ("final-absent-" + TARGET + ".log")).write_text(
            "package:" + TARGET
        )
        report = self.run_audit()
        self.assertFalse(report["passed"])
        self.assertTrue(report["units"][2]["issues"])
        self.assertIn("Cleanup:", " ".join(report["issues"]))

    def worker_log(self, name, body):
        write(self.worker / name, body)
        self.worker_proof["artifacts_sha256"][name] = digest(self.worker / name)
        write(self.worker / "c25.json", self.worker_proof)

    def test_exact_allowance_applies_independently_to_each_invocation(self):
        for name in ("build.log", "connected.log"):
            self.worker_log(
                name, "w: File.kt:1:2 fixture warning\nBUILD SUCCESSFUL in 6s\n"
            )
        report = self.run_audit()
        self.assertTrue(report["passed"], report["issues"])
        result = report["compiler_resource_warnings"]
        self.assertTrue(result["passed"])
        self.assertEqual(7, len(result["invocations"]))
        self.assertEqual(
            [0, 1, 1, 0, 0, 0, 0], [r["warning_count"] for r in result["invocations"]]
        )

    def test_all_green_xml_with_over_budget_worker_log_blocks_certificate(self):
        self.worker_log(
            "build.log",
            "w: File.kt:1:2 fixture warning\n" * 2 + "BUILD SUCCESSFUL in 6s\n",
        )
        report = self.run_audit()
        row = report["compiler_resource_warnings"]["invocations"][1]
        self.assertEqual(
            ("OVER_BUDGET", 2, 1),
            (row["status"], row["growth"][0]["observed"], row["growth"][0]["allowed"]),
        )
        self.assertFalse(report["passed"])
        self.assertFalse((self.root / "companion-full-complete.json").exists())

    def test_unsealed_missing_or_hash_mismatched_log_is_never_a_budget_pass(self):
        (self.worker / "build.log").unlink()
        self.worker_log("connected.log", "> Task :app:connectedDeviceTestAndroidTest\n")
        (self.root / "shard-1.log").write_text("BUILD SUCCESSFUL in 1s\n")
        report = self.run_audit()
        rows = {
            r["invocation"]: r
            for r in report["compiler_resource_warnings"]["invocations"]
        }
        for key in ("worker-build", "worker-connected", "shard-1"):
            self.assertEqual("UNPROVEN", rows[key]["status"])
        self.assertFalse((self.root / "companion-full-complete.json").exists())

    def test_historical_build_pin_is_explicit_and_only_available_to_the_replay(self):
        original = self.plan.pop("ordinary_build_log_sha256")
        write(self.root / "special-plan.json", self.plan)
        report = self.run_audit()
        self.assertFalse(report["passed"])
        self.assertFalse(
            warnings.audit(self.root, legacy_build_sha256="f" * 64)["passed"]
        )
        self.assertTrue(
            warnings.audit(self.root, legacy_build_sha256=original)["passed"]
        )
        self.assertFalse((self.root / "companion-full-complete.json").exists())

    def test_local_override_cannot_increase_the_frozen_warning_budget(self):
        write(self.gate.repo / warnings.BUDGET, {"version": 1, "warnings": []})
        report = self.run_audit()
        self.assertTrue(
            any("differs from session freeze" in issue for issue in report["issues"])
        )
        self.assertFalse((self.root / "companion-full-complete.json").exists())
