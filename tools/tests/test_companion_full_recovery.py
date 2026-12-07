"""Host-only restart/ownership checks; all contact with a physical Android device is replaced."""
import json
from pathlib import Path
import subprocess
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch
import uuid

from tools import companion_full_recovery as recover
from tools.run_android_tests import COVERAGE_INPUT, RESULTS, Gate, TARGET, TEST_PACKAGE, command


class InterruptedShardTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        repo = Path(temp.name).resolve()
        (repo / "android").mkdir()
        self.gate = Gate(repo)
        self.session = str(uuid.uuid4())
        self.put(self.gate.run / "session.json", {"session_id": self.session})
        self.fixture = self.gate.run / "shard-1-backend"
        self.fixture.mkdir()
        self.log = self.gate.run / "shard-1.log"
        self.log.touch()
        self.put(self.gate.run / "shard-1-started.json", {
            "session_id": self.session, "shard_index": 1, "run_id": self.gate.run.name})
        self.host = self.enterContext(patch("tools.companion_full_recovery.Host")).return_value
        self.host.pids.return_value = set()

    @staticmethod
    def put(path, value):
        path.write_text(json.dumps(value))

    def ended(self):
        proc = subprocess.Popen([sys.executable, "-c", "pass"], start_new_session=True)
        proc.wait(timeout=5)
        recover.record_owner(self.log, proc)
        return proc.pid

    def test_live_process_group_blocks_all_device_use(self):
        child = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(30)"], start_new_session=True)
        try:
            recover.record_owner(self.log, child)
            with self.assertRaisesRegex(recover.RecoveryUnsafe, "still exists"):
                recover.recover_unsealed_shard(self.gate, 1)
        finally:
            child.terminate()
            child.wait(timeout=5)
        self.host.pids.assert_not_called()
        self.assertFalse((self.gate.run / "shard-1-interrupted.json").exists())

    def test_absent_owner_in_the_launch_window_blocks_without_cleaning(self):
        with self.assertRaisesRegex(recover.RecoveryUnsafe, "owner.json"):
            recover.recover_unsealed_shard(self.gate, 1)
        self.host.pids.assert_not_called()
        self.ended()
        (self.fixture / "joint-backend-process.log").touch()
        with self.assertRaisesRegex(recover.RecoveryUnsafe, "joint-backend-process.log.owner"):
            recover.recover_unsealed_shard(self.gate, 1)

    def test_complete_originals_are_quarantined_once_after_owners_exit(self):
        pid = self.ended()
        for location, name in ((RESULTS, "TEST-original.xml"), (COVERAGE_INPUT, "device.ec")):
            source = self.gate.build / location
            source.mkdir(parents=True)
            (source / name).write_bytes(b"original even if incomplete")
        record = recover.recover_unsealed_shard(self.gate, 1)
        self.assertEqual({"shard-1.log": pid}, record["terminated_groups"])
        self.assertEqual("interrupted_unsealed", record["status"])
        self.assertEqual({"shard-1-results/TEST-original.xml", "shard-1-coverage/device.ec"}, set(record["artifact_sha256"]))
        self.assertFalse((self.gate.run / "shard-1-capture.json").exists())
        self.assertEqual(record, recover.recover_unsealed_shard(self.gate, 1))
        self.host.pids.assert_called_once()
        (self.gate.run / "shard-1-coverage/device.ec").write_bytes(b"changed")
        with self.assertRaisesRegex(recover.RecoveryUnsafe, "changed"):
            recover.recover_unsealed_shard(self.gate, 1)

    def test_remaining_target_or_owned_reverse_blocks_without_removal(self):
        self.ended()
        self.host.pids.return_value = {44}
        with self.assertRaisesRegex(recover.RecoveryUnsafe, "target is still running"):
            recover.recover_unsealed_shard(self.gate, 1)
        self.host.pids.return_value = set()
        (self.fixture / "joint-reverse.log").touch()
        (self.fixture / "joint-backend").mkdir()
        self.put(self.fixture / "joint-backend/ready.json", {"url": "http://127.0.0.1:23785"})
        self.host.text.return_value = "UsbFfs tcp:23785 tcp:23785"
        with self.assertRaisesRegex(recover.RecoveryUnsafe, "reverse port"):
            recover.recover_unsealed_shard(self.gate, 1)
        self.host.text.return_value = "UsbFfs tcp:23456 tcp:23456"
        self.assertEqual(["tcp:23785"], recover.recover_unsealed_shard(self.gate, 1)["released_reverse_ports"])

    def test_tls_joint_and_recovery_ports_still_require_original_process_and_mapping_exit(self):
        self.ended()
        for directory in ("joint-backend", "recovery-backend"):
            (self.fixture / directory).mkdir()
        for name in ("joint-reverse", "recovery-reverse-source", "recovery-reverse-restored"):
            (self.fixture / (name + ".log")).touch()
        self.put(self.fixture / "joint-backend/ready.json", {"url": "https://127.0.0.1:23785"})
        recovery = self.fixture / "recovery-backend/ready.json"
        for value in ("https://127.0.0.2:24001", "https://127.0.0.1:1023", "https://127.0.0.1:65536",
                      "https://127.0.0.1:24001/health", "https://example.invalid:24001"):
            with self.subTest(value=value):
                self.put(recovery, {"source_url": "https://127.0.0.1:24000", "restored_url": value})
                with self.assertRaisesRegex(recover.RecoveryUnsafe, "Unknown previously owned reverse port"):
                    recover.recover_unsealed_shard(self.gate, 1)
        self.put(recovery, {"source_url": "https://127.0.0.1:24000", "restored_url": "https://127.0.0.1:24001"})
        self.host.text.return_value = "UsbFfs tcp:24000 tcp:24000"
        with self.assertRaisesRegex(recover.RecoveryUnsafe, "reverse port"):
            recover.recover_unsealed_shard(self.gate, 1)
        self.host.text.return_value = "UsbFfs tcp:25001 tcp:25001"
        self.assertEqual(["tcp:23785", "tcp:24000", "tcp:24001"],
                         recover.recover_unsealed_shard(self.gate, 1)["released_reverse_ports"])

    def test_native_command_owner_is_opt_in(self):
        for active in (False, True):
            log = self.gate.run / ("test-with-owner.log" if active else "test-without-owner.log")
            command([sys.executable, "-c", "print('ok')"], self.gate.android, log, 10, echo=False, capture_owner=active)
            self.assertEqual(active, recover._owner_path(log).exists())
            if active:
                self.assertGreater(recover._ended(self.gate.run, log), 1)

    def test_final_cleanup_keeps_original_partial_and_replays_only_full_verified_receipt(self):
        root = self.gate.run
        (root / "final-stop-testbed.log").write_text("interrupted old attempt")
        calls = []
        def clean(gate, prefix):
            calls.append(prefix)
            for suffix, value in (("stop-testbed", ""), ("packages-tests", "package:" + TEST_PACKAGE),
                                  ("uninstall-tests", "Success"), ("packages-testbed", ""),
                                  ("absent-" + TARGET, ""), ("absent-" + TEST_PACKAGE, "")):
                (gate.run / f"{prefix}-{suffix}.log").write_text(value)
        receipt = recover.final_cleanup(self.gate, clean)
        self.assertRegex(receipt["prefix"], r"^final-resume-[0-9a-f]{32}$")
        self.assertEqual("interrupted old attempt", (root / "final-stop-testbed.log").read_text())
        self.assertEqual(receipt, recover.final_cleanup(self.gate, clean))
        self.assertEqual([receipt["prefix"]], calls)
        (root / (receipt["prefix"] + "-absent-" + TARGET + ".log")).write_text("package:" + TARGET)
        with self.assertRaisesRegex(recover.RecoveryUnsafe, "remains"):
            recover.final_cleanup(self.gate, clean)
        self.assertEqual(1, len(calls))

    def sealed_native(self, *, needs_joint=True):
        from tools.android_joint_backend import JOINT_CLASS
        from tools.tests.test_android_shards import discovery
        from tools.run_android_tests import digest

        log = self.gate.run / "ordinary-partition-1.log"
        log.write_text(discovery([(JOINT_CLASS if needs_joint else "com.dayforge.Other", "originalMethod")]))
        self.put(self.gate.run / "shard-1-capture.json", {
            "run_id": self.gate.run.name, "session_id": self.session,
            "shard_index": 1, "discovery_sha256": digest(log)})

    def test_sealed_native_xml_cannot_hide_an_active_backend_or_a_missing_owner(self):
        self.sealed_native()
        self.ended()
        log = self.fixture / "joint-backend-process.log"
        log.touch()
        with self.assertRaisesRegex(recover.RecoveryUnsafe, "joint-backend-process.log.owner"):
            recover.verify_sealed_shard_backend(self.gate, 1)
        child = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(30)"], start_new_session=True)
        try:
            recover.record_owner(log, child)
            with self.assertRaisesRegex(recover.RecoveryUnsafe, "still exists"):
                recover.verify_sealed_shard_backend(self.gate, 1)
            self.host.pids.assert_not_called()
        finally:
            child.terminate()
            child.wait(timeout=5)
        record = recover.verify_sealed_shard_backend(self.gate, 1)
        self.assertEqual("backend_incomplete", record["status"])
        self.assertTrue(record["target_absent"])
        self.assertFalse((self.fixture / "backend-capture.json").exists())
        self.assertEqual(record, recover.verify_sealed_shard_backend(self.gate, 1))
        self.host.pids.assert_called_once()

    def test_sealed_native_with_complete_original_backend_reopens_offline(self):
        self.sealed_native(needs_joint=False)
        self.put(self.fixture / "backend-capture.json", {"completed": True, "proof": {}})
        self.assertEqual("backend_complete", recover.verify_sealed_shard_backend(self.gate, 1)["status"])
        self.host.pids.assert_not_called()
