"""Host checks for the package-replacement PID boundary. No device operations."""
from pathlib import Path
from subprocess import CompletedProcess
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from tools.run_bound_count_upgrade import UpgradeHost
from tools.run_command_process_gates import Failed, TARGET


class BoundUpgradeProcessTest(unittest.TestCase):
    def test_receiver_must_exit_before_recovery_pid_can_be_observed(self):
        with TemporaryDirectory() as directory:
            folder = Path(directory)
            host = UpgradeHost("unused", "unused", folder, 600)
            calls = []

            def adb(*args, check=True):
                calls.append((args, check))
                if len(calls) == 1:
                    self.assertEqual((("shell", "am", "force-stop", TARGET), True), calls[-1])
                    return CompletedProcess([], 0, b"", b"")
                self.assertEqual((("shell", "pidof", TARGET), False), calls[-1])
                self.assertFalse((folder / "replacement-stop.json").exists())
                return CompletedProcess([], 0, b"21756\n", b"") if len(calls) == 2 else CompletedProcess([], 1, b"", b"")

            with patch.object(host, "call", side_effect=adb), patch.object(host, "pause") as wait:
                host.stop_replacement_process()
            self.assertEqual(3, len(calls))
            wait.assert_called_once()
            self.assertTrue((folder / "replacement-stop.json").is_file())

    def test_adb_error_is_not_evidence_of_no_process(self):
        with TemporaryDirectory() as directory:
            folder = Path(directory)
            host = UpgradeHost("unused", "unused", folder, 600)
            with patch.object(host, "call", side_effect=[
                CompletedProcess([], 0, b"", b""), CompletedProcess([], 1, b"", b"error: device disconnected")
            ]), self.assertRaises(Failed):
                host.stop_replacement_process()
            self.assertFalse((folder / "replacement-stop.json").exists())
