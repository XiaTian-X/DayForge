"""Host-only counterexamples for the C25 full-run witness. No Android execution."""
import json
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest import mock
import uuid
from xml.etree import ElementTree as ET
import zipfile

from tools import companion_full_worker as worker
from tools.run_android_tests import digest


def discovery(identities):
    lines = []
    for i, (cls, method) in enumerate(identities, 1):
        for code in (1, 0):
            lines.extend([f"INSTRUMENTATION_STATUS: class={cls}", f"INSTRUMENTATION_STATUS: test={method}",
                          f"INSTRUMENTATION_STATUS: current={i}", f"INSTRUMENTATION_STATUS: numtests={len(identities)}",
                          f"INSTRUMENTATION_STATUS_CODE: {code}"])
    return "\n".join([*lines, "INSTRUMENTATION_CODE: -1", ""])


class WorkerEvidenceTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.run_dir = Path(temp.name) / uuid.uuid4().hex
        self.run_dir.mkdir()
        run = self.run_dir
        self.session = str(uuid.uuid4())
        self.tree = "b" * 40
        self.members = {index: {(worker.SUITE, name)} for index, name in enumerate(worker.METHODS)}
        self.members[2].add(("com.dayforge.Other", "other"))
        self.kw = dict(session_id=self.session, android_tree=self.tree, partitions=self.members)
        self.binding = worker._binding(run, **self.kw)
        self.commands = worker._commands(self.session + "." + run.name, 2700)
        self.put("binding.json", self.binding)
        self.put("commands.json", self.commands)
        self.put("budgets.json", {"build_seconds": 1200, "connected_seconds": 2700, "method_ms": 150000})
        source = {"commit": "a" * 40, "trees": dict.fromkeys(worker.ASSETS, self.tree)}
        self.put("source-before.json", source)
        self.put("source-after.json", source)
        self.put("connected-exit.json", {"exit_code": 0})
        self.put("cleanup.json", {"owned_device": True, "cleanup_completed": True})
        self.put("connected.log", "Gradle executed")
        self.put("build.log", "Gradle built")
        self.put("model.log", "MI 6")
        self.put("registered-runners.log", f"instrumentation:{worker.COMPONENT} (target={worker.TARGET})")
        self.put("discovery.log", discovery(sorted(worker.EXPECTED)))
        self.put("worker-whole-discovery.log", discovery(sorted(set.union(*self.members.values()))))
        self.put("whole-suite-comparison.json", worker._comparison(run, self.members))
        images = {}
        for package in worker.PACKAGES:
            path = run / (package + ".apk")
            with zipfile.ZipFile(path, "w") as archive:
                archive.writestr("classes.dex", package.encode())
            images[package] = [{"path": f"/data/app/{package}/base.apk", "sha256": digest(path)}]
            self.put(package + "-badging.log", f"package: name='{package}'\napplication-debuggable")
            self.put(package + "-manifest.log", f'E: instrumentation (line=1)\n A: name="{worker.RUNNER}"\n A: targetPackage="{worker.TARGET}"')
            self.put("absent-" + package + ".log", "")
        self.put("discovery-installed.json", images)
        self.result = run / "results" / "MI 6 - 15"
        self.result.mkdir(parents=True)
        self.utp = self.result / "utp.0.log"
        self.utp.write_text("\n".join([f'app_package: "{worker.TARGET}"', f'test_package: "{worker.TEST_PACKAGE}"',
            f'test_runner_class: "{worker.RUNNER}"', *[f'args_map {{\n key: "{k}"\n value: "{v}"\n}}'
            for k, v in self.commands["args"].items()]]))
        (self.result / "test-result.textproto").write_text(f'test_suite_meta_data {{\nscheduled_test_case_count: 3\ndevice {{ id: "{worker.SERIAL}" }}\n}}')
        self.xml = run / "results" / "TEST-worker.xml"
        suite = ET.Element("testsuite", {"tests": "3", "skipped": "0", "errors": "0", "failures": "0"})
        props = ET.SubElement(suite, "properties")
        ET.SubElement(props, "property", {"name": "device", "value": "MI 6 - 15"})
        lines = []
        for i, method in enumerate(worker.METHODS):
            ET.SubElement(suite, "testcase", {"classname": worker.SUITE, "name": method, "time": "2.2"})
            pair = [f"12-01 04:34:1{i}.00{n} 123 456 I TestRunner: {action}: {method}({worker.SUITE})"
                    for n, action in enumerate(("started", "finished"))]
            (self.result / f"logcat-{worker.SUITE}-{method}.txt").write_text("\n".join(pair))
            lines.extend(pair)
        ET.ElementTree(suite).write(self.xml)
        self.put("live-events.log", "\n".join(lines))
        self.put("execution-installed.json", {"first_event": lines[0], "pid": 123, "installed": images,
                   "pids_before_hash": [123], "pids_after_hash": [123]})
        self.seal()

    def put(self, name, data):
        (self.run_dir / name).write_text(data if isinstance(data, str) else json.dumps(data))

    def seal(self):
        self.put("c25.json", worker._record(self.run_dir, self.binding, self.members))

    def check(self, **updates):
        return worker.validate_worker(self.run_dir, **(self.kw | updates))

    def test_same_run_restarts_from_archived_separate_apks_and_ordered_raw_events(self):
        for _ in range(2):
            record = self.check()
            self.assertTrue(record["passed"] and record["whole_suite_matches"])
            self.assertEqual([123], record["process_ids"])
            self.assertEqual([0, 1, 2], [r["ordinary_shard"] for r in record["cases"]])
            self.assertEqual(set(worker.PACKAGES), set(record["apk_sha256"]))

    def k60_evidence(self):
        # Model the admitted serial without publishing hardware identifiers.
        serial = "synthetic-worker-device"
        allow = mock.patch.object(worker, "is_k60_serial", side_effect=lambda value: value == serial)
        allow.start()
        self.addCleanup(allow.stop)
        self.put("model.log", "23078RKD5C")
        self.put("product-device.log", "corot")
        self.put("sdk.log", "36")
        tree = ET.parse(self.xml)
        tree.find("./properties/property[@name='device']").set("value", "23078RKD5C - 16")
        tree.write(self.xml)
        k60_result = self.result.with_name("23078RKD5C - 16")
        self.result.rename(k60_result)
        self.result = k60_result
        proto = self.result / "test-result.textproto"
        bodies = "".join(f'test_result {{\n  test_case {{\n    test_class: "RealWidgetRefreshLifecycleTest"\n'
                         f'    test_package: "com.dayforge.widget"\n    test_method: "{method}"\n'
                         f'    device {{ id: "{serial}" }}\n  }}\n}}\n' for method in worker.METHODS)
        proto.write_text(proto.read_text().replace(worker.SERIAL, serial) + "\n" + bodies)
        info = self.result / "device-info.pb"
        info.write_bytes(bytes((10, len(serial))) + serial.encode("ascii") + b"\x12\x0236")
        return serial, proto, info

    def test_k60_replay_requires_ordinary_selected_serial_and_its_model_sdk_and_c25_utp(self):
        serial, proto, info = self.k60_evidence()
        record = worker._record(self.run_dir, self.binding, self.members, serial)
        self.put("c25.json", record)
        self.assertEqual(serial, self.check(expected_serial=serial)["serial"])
        self.assertIn(str(info.relative_to(self.run_dir)), record["artifacts_sha256"])
        self.assertTrue(worker.run_worker(SimpleNamespace(run=self.run_dir), expected_serial=serial, **self.kw)["passed"])
        with self.assertRaises(ValueError):
            self.check()
        with self.assertRaises(ValueError):
            self.check(expected_serial="unapproved-device")
        for name, original, changed in (
            ("model.log", "23078RKD5C", "MI 6"),
            ("product-device.log", "corot", "wrong"),
            ("sdk.log", "36", "35"),
        ):
            with self.subTest(name=name):
                self.put(name, changed)
                with self.assertRaisesRegex(ValueError, "device profile"):
                    self.check(expected_serial=serial)
                self.put(name, original)
        contents = proto.read_text()
        for part in ("test_suite_meta_data", "test_result"):
            with self.subTest(changed_device=part):
                start = contents.index(part + " {")
                proto.write_text(contents[:start] + contents[start:].replace(serial, "wrong-device", 1))
                with self.assertRaisesRegex(ValueError, "ordinary device serial|UTP case device"):
                    self.check(expected_serial=serial)
        proto.write_text(contents)
        info.write_bytes(info.read_bytes()[:-2] + b"35")
        with self.assertRaisesRegex(ValueError, "UTP device profile"):
            self.check(expected_serial=serial)

    def test_c25_refuses_new_run_on_another_live_device_before_build_or_install(self):
        fresh = self.run_dir.parent / uuid.uuid4().hex
        fresh.mkdir()
        gate = SimpleNamespace(run=fresh, serial="different-device")
        with mock.patch.dict("os.environ", {"ANDROID_SERIAL": worker.SERIAL}):
            with self.assertRaisesRegex(ValueError, "authorized device"):
                worker.run_worker(gate, **self.kw)
        self.assertEqual([], list(fresh.iterdir()))

    def test_other_session_or_mapping_cannot_reuse_previous_process(self):
        with self.assertRaises(ValueError):
            self.check(session_id=str(uuid.uuid4()))
        with self.assertRaises(ValueError):
            self.check(partitions={0: self.members[1], 1: self.members[0], 2: self.members[2]})
        self.utp.write_text(self.utp.read_text().replace(self.session, str(uuid.uuid4())))
        with self.assertRaisesRegex(ValueError, "runner arguments"):
            self.seal()

    def test_inconsistent_original_log_or_split_process_is_rejected(self):
        path = next(self.result.glob("logcat-*"))
        path.write_text(path.read_text().replace("123 456", "987 456"))
        with self.assertRaisesRegex(ValueError, "case log"):
            self.seal()
        live = self.run_dir / "live-events.log"
        live.write_text(live.read_text().replace("123 456", "987 456", 1))
        with self.assertRaisesRegex(ValueError, "single process"):
            self.seal()

    def test_original_failure_is_retained_with_nonzero_gradle_exit(self):
        raw = ET.parse(self.xml)
        raw.getroot().set("failures", "1")
        ET.SubElement(raw.find("testcase"), "failure").text = "original error"
        raw.write(self.xml)
        self.put("connected-exit.json", {"exit_code": 1})
        self.seal()
        record = self.check()
        self.assertFalse(record["passed"])
        self.assertEqual(["FAIL", "PASS", "PASS"], [r["state"] for r in record["cases"]])
        self.assertIsNotNone(record["cases"][0]["failure_sha256"])
        self.assertEqual(1, record["exit_code"])

    def test_worker_profile_only_identity_is_preserved_and_invalidates_full_match(self):
        members = sorted(set.union(*self.members.values()) | {("helper.Other", "extra")})
        self.put("worker-whole-discovery.log", discovery(members))
        comparison = worker._comparison(self.run_dir, self.members)
        self.put("whole-suite-comparison.json", comparison)
        self.seal()
        self.assertFalse(self.check()["whole_suite_matches"])
        self.assertEqual([["helper.Other", "extra"]], comparison["only_worker"])

    def test_changed_apk_cleanup_or_added_coverage_is_rejected(self):
        apk = self.run_dir / (worker.TEST_PACKAGE + ".apk")
        contents = apk.read_bytes()
        apk.write_bytes(contents + b"other")
        with self.assertRaisesRegex(ValueError, "Installed APK"):
            self.seal()
        apk.write_bytes(contents)
        self.put("absent-" + worker.TARGET + ".log", "package:" + worker.TARGET)
        with self.assertRaisesRegex(ValueError, "package absence"):
            self.seal()
        self.put("absent-" + worker.TARGET + ".log", "")
        coverage = self.run_dir / "execution-coverage"
        coverage.mkdir()
        (coverage / "unexpected.ec").write_bytes(b"data")
        with self.assertRaisesRegex(ValueError, "coverage execution"):
            self.seal()

    def test_interrupted_seal_recovers_only_from_this_runs_complete_originals(self):
        terminal = self.run_dir / "c25.json"
        terminal.unlink()
        gate = SimpleNamespace(run=self.run_dir)
        restored = worker.run_worker(gate, **self.kw)
        self.assertEqual(restored, self.check())
        terminal.unlink()
        (self.run_dir / "cleanup.json").unlink()
        with self.assertRaisesRegex(ValueError, "cleanup.json"):
            worker.run_worker(gate, **self.kw)
        self.assertFalse(terminal.exists())

    def test_unsuccessful_cleanup_leaves_failure_receipt(self):
        class FailedCleanup:
            run = self.run_dir
            owned_device = True

            def cleanup(self):
                raise ValueError("disconnected during final uninstall")

        with self.assertRaisesRegex(ValueError, "disconnected"):
            worker._cleanup(FailedCleanup())
        self.assertEqual({"owned_device": True, "cleanup_completed": False},
                         json.loads((self.run_dir / "cleanup.json").read_text()))
