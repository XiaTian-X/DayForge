"""Rehearsal guards and independent recovery oracle; never execute Docker locally."""

from copy import deepcopy
import json
import subprocess
import unittest
from unittest.mock import patch

from tools.verify_container import (
    compare_restored,
    require_hosted_ci,
    require_statuses,
    run,
)


class ContainerVerificationTest(unittest.TestCase):
    def test_only_hosted_ci_can_execute_docker(self):
        for environment in (
            {},
            {"GITHUB_ACTIONS": "true"},
            {"GITHUB_ACTIONS": "true", "RUNNER_ENVIRONMENT": "self-hosted"},
        ):
            with self.subTest(environment=environment), self.assertRaises(RuntimeError):
                require_hosted_ci(environment)
        require_hosted_ci(
            {"GITHUB_ACTIONS": "true", "RUNNER_ENVIRONMENT": "github-hosted"}
        )
        with (
            patch.dict("os.environ", {}, clear=True),
            patch("subprocess.run") as process,
        ):
            with self.assertRaises(RuntimeError):
                run("sha256:" + "a" * 64)
            process.assert_not_called()

    def test_simulated_engine_keeps_trust_outside_volumes_and_recreates_only_after_verified_restore(
        self,
    ):
        key = "01000000-0000-4000-8000-000000000001"
        old = "02000000-0000-4000-8000-000000000001"
        new = "03000000-0000-4000-8000-000000000001"
        baseline = {
            "instance": key,
            "epoch": old,
            "device": "fixture",
            "body_sha256": ["push", "timer"],
        }
        first = {"identity": key, "epoch": old, "tables": {"facts": {"rows": 8}}}
        changed = dict(first, tables={"facts": {"rows": 9}})
        live, row, installed, restored = False, first, False, False
        invocations, volumes, launches, verified_epochs = [], [], [], []

        def engine(argv, **kwargs):
            nonlocal live, row, installed, restored
            self.assertEqual(argv[0], "docker")
            invocations.append(argv)
            env = kwargs.get("env", {})
            stdout, stderr, status = "", "", 0
            if argv[1:3] == ["volume", "create"]:
                volumes.append(argv[-1])
            elif argv[1:3] == ["volume", "rm"]:
                self.assertEqual(argv[3:], volumes)
            elif argv[1:3] == ["run", "--detach"]:
                epoch = env["DAYFORGE_EXPECTED_SYNC_EPOCH"]
                self.assertEqual(env["DAYFORGE_EXPECTED_INSTANCE_ID"], key)
                self.assertIn(epoch, verified_epochs)
                self.assertNotIn("ADMIN_PASSWORD", argv)
                launches.append(epoch)
                live = True
            elif argv[1] == "stop":
                self.assertTrue(live)
                live = False
            elif argv[1] == "start":
                self.assertFalse(
                    restored, "stale running container must be replaced after recovery"
                )
                live = True
            elif "--probe" in argv:
                stage = argv[-1]
                if argv[1] == "exec":
                    self.assertTrue(live)
                else:
                    self.assertFalse(live)
                if stage == "seed":
                    self.assertTrue(installed)
                    stdout = json.dumps(baseline)
                elif stage == "mutate":
                    row = changed
                elif stage == "snapshot":
                    stdout = json.dumps(row)
                elif stage == "backup-path":
                    stdout = "/app/backups/base.db"
                elif stage == "corrupt-backup":
                    stdout = "/app/backups/corrupt/base.db"
                elif stage == "verify":
                    self.assertTrue(restored)
                    self.assertEqual(baseline, json.loads(env["DAYFORGE_CI_CAPTURE"]))
                    self.assertEqual(env["DAYFORGE_EXPECTED_SYNC_EPOCH"], new)
            elif "src.storage.cli" in argv:
                self.assertFalse(live)
                command = argv[argv.index("src.storage.cli") + 1]
                if command == "sqlite-first-install":
                    self.assertFalse(installed)
                    self.assertNotIn("DAYFORGE_EXPECTED_INSTANCE_ID", env)
                    stdout = json.dumps(
                        {
                            "protocol_version": 5,
                            "server_instance_id": key,
                            "sync_epoch": old,
                        }
                    )
                    installed = True
                elif command == "sqlite-verify-startup":
                    epoch = argv[argv.index("--expected-epoch") + 1]
                    if restored and epoch == old:
                        status, stderr = 1, "first-release recovery epoch mismatch"
                    else:
                        self.assertEqual(epoch, new if restored else old)
                        verified_epochs.append(epoch)
                elif command == "sqlite-backup":
                    self.assertEqual(
                        "/app/backups", argv[argv.index("--backup-dir") + 1]
                    )
                elif command == "sqlite-restore":
                    self.assertEqual(key, argv[argv.index("--expected-instance") + 1])
                    self.assertEqual(
                        "/app/backups", argv[argv.index("--safety-backup-dir") + 1]
                    )
                    if argv[argv.index("--backup-file") + 1].startswith(
                        "/app/backups/corrupt/"
                    ):
                        status, stderr = 1, "backup checksum mismatch"
                    else:
                        restored = True
                        row = dict(first, epoch=new)
                        stdout = (
                            "pre_restore_backup=/app/backups/safety.db\nsync_epoch="
                            + new
                        )
            elif argv[-3:] == ["alembic", "upgrade", "ci_invalid_revision"]:
                self.assertFalse(live)
                status, stderr = (
                    1,
                    "Can't locate revision identified by 'ci_invalid_revision'",
                )
            if argv[1] == "run":
                mounts = [argv[i + 1] for i, arg in enumerate(argv) if arg == "--mount"]
                self.assertIn(f"type=volume,src={volumes[0]},dst=/app/data", mounts)
                self.assertIn(f"type=volume,src={volumes[1]},dst=/app/backups", mounts)
            return subprocess.CompletedProcess(argv, status, stdout, stderr)

        with (
            patch.dict(
                "os.environ",
                {
                    "GITHUB_ACTIONS": "true",
                    "RUNNER_ENVIRONMENT": "github-hosted",
                    "DAYFORGE_EXPECTED_INSTANCE_ID": "must not be inherited",
                },
                clear=True,
            ),
            patch("subprocess.run", side_effect=engine),
            patch("builtins.print"),
        ):
            run("sha256:" + "a" * 64)
        self.assertEqual(launches, [old, new])
        self.assertEqual(verified_epochs, [old, new])
        self.assertEqual(len(set(volumes)), 2)
        self.assertEqual(invocations[-1][1:3], ["volume", "rm"])

    def test_partial_empty_or_rejected_acknowledgements_fail(self):
        require_statuses({"results": [{"status": "applied"}] * 7}, "applied", 7)
        for values in ([], ["applied"] * 6, ["applied"] * 8, ["rejected"] * 7):
            with self.subTest(values=values), self.assertRaises(RuntimeError):
                require_statuses(
                    {"results": [{"status": value} for value in values]}, "applied", 7
                )

    def test_restore_checks_content_identity_and_epoch_not_only_counts(self):
        before = {
            "tables": {"events": {"rows": 1, "sha256": "original"}},
            "identity": "server",
            "epoch": "old",
        }
        after = dict(before, epoch="new")
        compare_restored(before, after)
        for broken in (before, dict(after, identity="other"), dict(after, tables={})):
            with self.subTest(broken=broken), self.assertRaises(RuntimeError):
                compare_restored(before, broken)
        changed = deepcopy(after)
        changed["tables"]["events"]["sha256"] = "same-count-different-fact"
        with self.assertRaises(RuntimeError):
            compare_restored(before, changed)


if __name__ == "__main__":
    unittest.main()
