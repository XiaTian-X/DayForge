"""Exercise K60 preinstall/permission boundaries without touching any device."""

import contextlib
import hashlib
import json
import tempfile
import time
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch

from tools import companion_k60_permission as permission
from tools.run_android_tests import TARGET


class K60PermissionTest(unittest.TestCase):
    def setUp(self):
        tmp = self.enterContext(tempfile.TemporaryDirectory())
        self.serial = "synthetic-phone"
        self.enterContext(patch("tools.companion_full_shards.K60_SERIAL_SHA256", hashlib.sha256(self.serial.encode()).hexdigest()))
        self.gate = SimpleNamespace(run=Path(tmp), serial=self.serial, adb="unused", adb_command=Mock(side_effect=self.adb))
        self.path = "/data/app/testbed/base.apk"
        self.pair = ["a"*64, "b"*64]
        self.installed_sha = self.pair[0]
        self.present = True
        self.mode = self.enterContext(patch.object(permission, "Host")).return_value
        self.admit = self.enterContext(patch.object(permission, "_admitted"))
        self.plan = {"serial": self.serial, "session_id": "session-1", "ordinary_apk_sha256": self.pair,
                     "started_unix": time.time(), "session_seconds": 112500}

    def adb(self, name, *args, **kwargs):
        if args[:4] == ("shell", "pm", "list", "packages"):
            raw = "package:" + TARGET if self.present else ""
        elif args == ("install", "--user", "0", str(self.gate.run / "ordinary-apks" / (TARGET + ".apk"))):
            self.present = True
            raw = "Success"
        elif args == ("shell", "pm", "path", "--user", "0", TARGET):
            self.assertTrue(self.present)
            raw = "package:" + self.path
        elif args == ("shell", "sha256sum", self.path):
            raw = self.installed_sha + "  " + self.path
        else:
            self.assertEqual(args, ("shell", "am", "start", "-W", "--user", "0", "-a",
                             "android.settings.APPLICATION_DETAILS_SETTINGS", "-d", "package:" + TARGET, "-p", "com.android.settings"))
            raw = "Status: ok"
        file = self.gate.run / (name + ".log")
        file.write_text(raw + "\n")
        return file

    def run_shard(self, *modes):
        self.mode.text.side_effect = modes
        permission.prepare_new_shard(self.gate, 2, self.plan)
        self.admit.assert_called_once_with(self.gate, self.pair)
        for call in self.mode.text.call_args_list:
            self.assertEqual(call.args, ("shell", "cmd", "appops", "get", "--user", "0", TARGET, "10021"))
        directory, = self.gate.run.glob("shard-2-permission-*")
        self.assertEqual(json.loads((directory / "ready.json").read_text())["mode"], "allow")
        return directory

    def test_already_allowed_same_apk_does_not_reinstall_or_open_settings(self):
        directory = self.run_shard("MIUIOP(10021): allow; rejectTime=old", "10021: allow")
        self.assertFalse((directory / "owner-action-required.json").exists())
        self.assertFalse((directory / "preinstall.log").exists())
        self.mode.pause.assert_not_called()

    def test_uncounted_fresh_install_settles_to_explicit_ignore_then_waits_for_actual_allow(self):
        self.present = False
        directory = self.run_shard("No operations.", "MIUIOP(10021): ignore", "10021: ignore", "10021: allow", "10021: allow")
        proof = json.loads((directory / "owner-action-required.json").read_text())
        self.assertTrue(proof["settings_opened"])
        self.assertEqual("ignore", proof["initial_mode"])
        self.assertTrue((directory / "preinstall.log").exists())
        self.assertEqual(3, self.mode.pause.call_count)

    def test_default_without_operation_history_can_be_changed_by_owner(self):
        directory = self.run_shard("No operations.", "No operations.", "10021: allow", "10021: allow")
        self.assertEqual("default", json.loads((directory / "owner-action-required.json").read_text())["initial_mode"])

    def test_wrong_installed_bytes_are_left_untouched(self):
        self.installed_sha = self.pair[1]
        with self.assertRaisesRegex(ValueError, "Installed image mismatch"):
            self.run_shard("10021: allow")
        self.mode.text.assert_not_called()
        self.assertFalse(list(self.gate.run.rglob("preinstall.log")))

    def test_uid_mode_or_stale_allow_does_not_authorize_new_business(self):
        for raw in ("Uid mode: MIUIOP(10021): allow", "10021: ignore\nUid mode: 10021: allow", ""):
            with self.subTest(raw=raw), self.assertRaisesRegex(Exception, "Cannot establish"):
                self.run_shard(raw)
        with self.assertRaisesRegex(Exception, "changed before"):
            self.run_shard("10021: allow", "10021: ignore")
        self.assertFalse(list(self.gate.run.rglob("ready.json")))

    def test_preparation_runs_only_before_new_fixture_not_for_sealed_or_interrupted_shards(self):
        from tools import run_companion_full as runner
        g = self.gate
        (g.run / "shard-0-capture.json").write_text("{}")
        (g.run / "shard-1-backend").mkdir()
        self.plan["shard_seconds"] = [32400, 36000, 32400]
        ordinary = {i: (set(), None) for i in range(3)}
        events = []
        def preparation(*args):
            self.assertFalse((g.run / "shard-2-backend").exists())
            events.append("prepared")
        self.enterContext(patch.object(permission, "prepare_new_shard", side_effect=preparation))
        self.enterContext(patch.object(runner, "state"))
        self.enterContext(patch("tools.companion_full_recovery.verify_sealed_shard_backend"))
        self.enterContext(patch("tools.companion_full_recovery.recover_unsealed_shard", return_value={"status": "incomplete"}))
        self.enterContext(patch("tools.companion_full_shards.run_ordinary_shard", return_value={"status":"passed"}))
        @contextlib.contextmanager
        def backend(fixture, cases):
            self.assertEqual(["prepared"], events)
            self.assertTrue((g.run / "shard-2-backend").is_dir())
            events.append("backend")
            yield []
        self.enterContext(patch.object(runner, "backend_for_cases", side_effect=backend))
        self.assertEqual(["passed", "incomplete", "passed"], [r["status"] for r in runner.run_shards(g,self.plan,ordinary)])
        self.assertEqual(["prepared", "backend"], events)
