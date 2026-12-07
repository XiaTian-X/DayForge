"""Owned host/USB lifecycle boundaries; not Android/FastAPI behavior evidence."""

from contextlib import closing
import hashlib
import io
import json
import signal
import sqlite3
import subprocess
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch
from uuid import uuid4

from tools.android_joint_backend import (
    CONFIG_PHASE_ARGUMENT,
    CONFIG_PHASE_CASES,
    DIRECT_SENDER_PHASE_CASES,
    JOINT_CLASS,
    JOINT_MATERIAL_CLASS,
    JOINT_SCHEDULER_CLASS,
    JOINT_RECOVERY_CLASS,
    backend_for_cases,
    fixture_environment,
    validate_config_receipts,
    verify_config_worker_cursor,
)


class OwnedHostTestCase(unittest.TestCase):
    def setUp(self):
        self.context = object()
        tls = patch(
            "tools.android_joint_backend.ssl.create_default_context",
            return_value=self.context,
        )
        self.load_ca = tls.start()
        self.addCleanup(tls.stop)

    def sync_environment(self, argv, **kwargs):
        self.assertEqual(
            ["uv", "sync", "--frozen", "--project", str(self.root / "backend")], argv
        )
        self.assertTrue(kwargs["check"])
        self.assertEqual(self.root, kwargs["cwd"])
        self.assertEqual(
            str(self.root / "backend/.venv"), kwargs["env"]["UV_PROJECT_ENVIRONMENT"]
        )


class AndroidJointBackendTest(OwnedHostTestCase):
    def setUp(self):
        super().setUp()
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        config = self.root / "backend/src/config.py"
        config.parent.mkdir(parents=True)
        config.write_text(
            "class Settings:\n    DATABASE_URL: str\n    JWT_SECRET_KEY: str\n    ENVIRONMENT: str\n    ASSET_ROOT: str\n"
        )
        self.gate = SimpleNamespace(
            repo=self.root, run=self.root, adb_command=Mock(), evidence={}
        )
        self.expected = {(JOINT_CLASS, "actualJoint")}
        self.process = Mock(pid=45001, returncode=None)
        self.process.poll.side_effect = lambda: self.process.returncode
        self.process.wait.side_effect = self.wait
        self.replica = dict(
            server_instance_id="f4e5d9da-7bba-45a3-9408-f1e9fbe20c53",
            sync_epoch="09cbe629-df78-43b8-aff4-42c7d80b48bb",
        )
        self.proof = self.replica | {
            "valid": True,
            "active_timer_count": 0,
            "protocol_version": 5,
        }
        self.url = "https://127.0.0.1:45001"
        for target, replacement in (
            ("tools.android_joint_backend.subprocess.run", self.sync_environment),
            ("tools.android_joint_backend.subprocess.Popen", self.start),
            ("tools.android_joint_backend.os.killpg", Mock()),
            ("tools.android_joint_backend.urlopen", self.identity),
        ):
            item = (
                patch(target, side_effect=replacement)
                if callable(replacement)
                else patch(target, replacement)
            )
            item.start()
            self.addCleanup(item.stop)
        output = patch("sys.stdout", new=io.StringIO())
        output.start()
        self.addCleanup(output.stop)

    def identity(self, url, *, timeout, context):
        self.assertIs(context, self.context)
        self.assertTrue(url.startswith(self.url))
        self.load_ca.assert_called_once_with(
            cafile=self.root / "android/app/build/first-release-test-tls/host/ca.pem"
        )
        response = io.StringIO(
            json.dumps(
                self.replica
                | {"protocol_version": 5, "capabilities": ["dayforge_first_release_v1"]}
            )
        )
        response.status = 200
        return response

    def start(self, argv, **kwargs):
        self.assertEqual(self.root, kwargs["cwd"])
        self.assertEqual(str(self.root / "backend"), kwargs["env"]["PYTHONPATH"])
        self.assertTrue(kwargs["start_new_session"])
        self.assertEqual(
            [
                str(self.root / "backend/.venv/bin/python"),
                "-m",
                "tests.android_joint_server",
            ],
            argv[:3],
        )
        self.assertEqual(
            [
                "--tls-directory",
                str(self.root / "android/app/build/first-release-test-tls/host"),
                "--directory",
            ],
            argv[3:-1],
        )
        self.directory = Path(argv[-1])
        self.directory.mkdir()
        (self.directory / "ready.json").write_text(
            json.dumps(self.replica | {"url": self.url})
        )
        return self.process

    def wait(self, timeout):
        self.assertEqual(15, timeout)
        self.process.returncode = 0
        (self.directory / "complete.json").write_text(json.dumps(self.proof))
        return 0

    def test_unrelated_classes_do_not_start_backend_or_mutate_phone(self):
        with backend_for_cases(
            self.gate, {("com.dayforge.UnrelatedTest", "one")}
        ) as args:
            self.assertEqual([], args)
        self.gate.adb_command.assert_not_called()
        self.assertFalse((self.root / "joint-backend").exists())

    def test_direct_sender_phases_use_their_existing_local_peer_without_host_backend(self):
        with backend_for_cases(self.gate, DIRECT_SENDER_PHASE_CASES) as args:
            self.assertEqual([], args)
        self.gate.adb_command.assert_not_called()
        self.assertFalse((self.root / "joint-backend").exists())

    def test_failed_frozen_sync_never_starts_peer_or_touches_phone(self):
        failure = subprocess.CalledProcessError(1, ["uv", "sync"])
        with (
            patch("tools.android_joint_backend.subprocess.run", side_effect=failure),
            patch("tools.android_joint_backend.subprocess.Popen") as launch,
            self.assertRaises(subprocess.CalledProcessError),
            backend_for_cases(self.gate, self.expected),
        ):
            self.fail("failed preparation yielded a peer")
        launch.assert_not_called()
        self.gate.adb_command.assert_not_called()

    def test_material_joint_class_alone_provisions_the_actual_owned_peer(self):
        with backend_for_cases(
            self.gate, {(JOINT_MATERIAL_CLASS, "actualMaterial")}
        ) as args:
            self.assertEqual(3, len(args))
        self.assertEqual(self.proof, self.gate.evidence["joint_backend"])
        self.gate.adb_command.assert_any_call(
            "joint-reverse-remove", "reverse", "--remove", "tcp:45001"
        )

    def config_receipts(self):
        structures = ["metric", "plan_node", "plan_node", "activity_metric_link", "plan_node"]
        def create(kind):
            return dict(operation_id=str(uuid4()), entity_uuid=str(uuid4()), entity_type=kind,
                        status="applied", action="upsert")
        old = [create(kind) for kind in structures]
        facts = [create(kind) for kind in ["activity_event", "metric_observation", "activity_event"]]
        deleted = [row | {"operation_id": str(uuid4()), "action": "delete"} for row in old]
        return old + facts + deleted + [create(kind) for kind in structures]

    def test_server_phase_receipts_reject_incomplete_swapped_and_unrelated_replacements(self):
        rows = self.config_receipts()
        validate_config_receipts(rows)
        for bad in (
            rows[:-1], rows[:7] + rows[8:9] + rows[7:8] + rows[9:],
            rows[:-1] + [rows[-1] | {"status": "rejected"}],
            rows[:-1] + [rows[-1] | {"operation_id": rows[0]["operation_id"]}],
            rows[:8] + [rows[8] | {"entity_uuid": str(uuid4())}] + rows[9:],
            rows[:-1] + [rows[-1] | {"entity_uuid": rows[4]["entity_uuid"]}],
        ):
            with self.subTest(last=bad[-1]), self.assertRaises(ValueError):
                validate_config_receipts(bad)

    def config_cursor_fixture(self, directory):
        rows = self.proof["config_phase_receipts"]
        account, device, installation = (str(uuid4()) for _ in range(3))
        with closing(sqlite3.connect(directory / "joint.sqlite")) as db:
            db.executescript("""
                CREATE TABLE users(id,username,public_id);
                CREATE TABLE client_devices(id,public_id,installation_id,user_id);
                CREATE TABLE sync_changes(sequence,recipient_user_id,origin_operation_id,origin_user_id,origin_device_id);
                CREATE TABLE sync_operations(operation_id,user_id,device_id);
            """)
            db.execute("INSERT INTO users VALUES(1,?,?)", ("joint-config-phases", account))
            db.execute("INSERT INTO client_devices VALUES(2,?,?,1)", (device, installation))
            for number, row in enumerate(rows, 1):
                # Gaps in the global sequence belong to other accounts.
                db.execute("INSERT INTO sync_changes VALUES(?,1,?,1,2)", (number * 3, row["operation_id"]))
                db.execute("INSERT INTO sync_operations VALUES(?,1,2)", (row["operation_id"],))
            db.commit()
        fields = ["dayforge-config-worker-cursor-v1", account, self.replica["server_instance_id"], self.replica["sync_epoch"],
                  device, installation, "24", "54", *sorted(r["operation_id"] for r in rows[:8]),
                  *sorted(r["operation_id"] for r in rows[8:])]
        digest = hashlib.sha256("\n".join(fields).encode()).hexdigest()
        report = self.root / "targeted-results/device/logcat-com.dayforge.data.repository.RealBackendConfigPhasesTest-phase4AcceptAndVerifyReplacement.txt"
        report.parent.mkdir(parents=True)
        report.write_text(f"12-06 19:30:00.000  4000  4050 I ConfigCursorProof: v1 24 54 {digest}\n")
        return report

    def test_companion_shard_uses_only_its_sibling_result_and_rechecks_the_original_offline(self):
        from tools.companion_full_results import backend_proof
        self.proof["config_phase_receipts"] = self.config_receipts()
        session = self.root
        fixture = session / "shard-1-backend"
        directory = fixture / "joint-backend"
        directory.mkdir(parents=True)
        results = session / "shard-1-results"
        original = self.config_cursor_fixture(directory)
        output = results / "device" / original.name
        output.parent.mkdir(parents=True)
        output.write_text(original.read_text())
        # A decoy at the top-level targeted path cannot satisfy this particular shard.
        original.write_text("wrong partition")
        cursor = verify_config_worker_cursor(fixture, directory, self.proof, result_directory=results)
        (directory / "config-worker-cursor.json").write_text(json.dumps(cursor))
        (directory / "complete.json").write_text(json.dumps(self.proof))
        (fixture / "backend-capture.json").write_text(json.dumps({"completed": True, "proof": {"joint_backend": self.proof}}))
        self.assertTrue(backend_proof(session, 1, CONFIG_PHASE_CASES))
        output.write_text(output.read_text().replace("24 54", "24 24"))
        with self.assertRaises(ValueError):
            backend_proof(session, 1, CONFIG_PHASE_CASES)

    def test_config_worker_cursor_rejects_missing_stale_and_wrong_source(self):
        directory = self.root / "joint-backend"
        directory.mkdir()
        self.proof["config_phase_receipts"] = self.config_receipts()
        log = self.config_cursor_fixture(directory)
        original = log.read_text()
        for bad in ("", original * 2, original.replace("24 54", "24 24"),
                    original.replace(" I ConfigCursorProof:", " E TestRunner: quoted I ConfigCursorProof:"),
                    original + original.replace("v1 ", "partial ")):
            log.write_text(bad)
            with self.subTest(bad=bad[:30]), self.assertRaises(ValueError):
                verify_config_worker_cursor(self.root, directory, self.proof)
        log.write_text(original)
        for changed in ({"sync_epoch": str(uuid4())}, {"server_instance_id": str(uuid4())}):
            with self.subTest(changed=changed), self.assertRaises(ValueError):
                verify_config_worker_cursor(self.root, directory, self.proof | changed)
        with closing(sqlite3.connect(directory / "joint.sqlite")) as db:
            db.execute("UPDATE sync_changes SET origin_user_id=9 WHERE sequence=54")
            db.commit()
        with self.assertRaises(ValueError):
            verify_config_worker_cursor(self.root, directory, self.proof)

    def test_complete_config_phases_alone_own_peer_and_freeze_limits(self):
        self.proof["config_phase_receipts"] = self.config_receipts()
        with backend_for_cases(self.gate, CONFIG_PHASE_CASES) as args:
            self.assertEqual(4, len(args))
            self.assertEqual(CONFIG_PHASE_ARGUMENT, args[-1])
            budget = json.loads((self.root / "config-phases-budget.json").read_text())
            self.assertEqual(sorted(name for _, name in CONFIG_PHASE_CASES), budget["methods"])
            self.assertEqual(150, budget["phase_seconds"])
            self.assertEqual(90, budget["replacement_worker_seconds"])
            self.assertEqual(630, budget["class_seconds_including_setup_handoffs_and_cleanup"])
            self.config_cursor_fixture(self.root / "joint-backend")
        self.assertEqual(self.proof, self.gate.evidence["joint_backend"])
        witnessed = json.loads((self.root / "joint-backend/config-worker-cursor.json").read_text())
        self.assertEqual((24, 54), (witnessed["before"], witnessed["after"]))

    def test_incomplete_config_class_cannot_start_a_peer_even_alongside_other_tests(self):
        partial = set(CONFIG_PHASE_CASES)
        partial.pop()
        with self.assertRaisesRegex(ValueError, "complete four configuration phases"):
            with backend_for_cases(self.gate, partial | self.expected):
                self.fail("Incomplete configuration phases yielded a peer")
        self.gate.adb_command.assert_not_called()
        self.assertFalse((self.root / "joint-backend").exists())

    def test_environment_cannot_import_deployment_data_or_supervisor_flags(self):
        with patch.dict(
            "os.environ",
            {
                "DATABASE_URL": "formal-db",
                "asset_root": "formal-assets",
                "JWT_SECRET_KEY": "formal-key",
                "ENVIRONMENT": "production",
                "UVICORN_ENV_FILE": "formal.env",
                "UV_ENV_FILE": "formal.env",
                "WEB_CONCURRENCY": "4",
            },
            clear=True,
        ):
            isolated = fixture_environment(self.root)
        self.assertNotIn("DATABASE_URL", isolated)
        self.assertNotIn("asset_root", isolated)
        self.assertNotIn("UVICORN_ENV_FILE", isolated)
        self.assertNotIn("UV_ENV_FILE", isolated)
        self.assertNotIn("WEB_CONCURRENCY", isolated)
        self.assertEqual("development", isolated["ENVIRONMENT"])
        self.assertNotEqual("formal-key", isolated["JWT_SECRET_KEY"])

    def test_scheduler_joint_class_requires_owned_peer_and_terminal_proof(self):
        with backend_for_cases(
            self.gate, {(JOINT_SCHEDULER_CLASS, "actualScheduler")}
        ) as args:
            self.assertEqual(3, len(args))
            self.assertEqual({}, self.gate.evidence)
        self.assertEqual(self.proof, self.gate.evidence["joint_backend"])
        self.gate.adb_command.assert_any_call(
            "joint-reverse-remove", "reverse", "--remove", "tcp:45001"
        )

    def test_owned_loopback_uses_no_rebind_and_removes_only_owned_port(self):
        with backend_for_cases(self.gate, self.expected) as args:
            self.assertEqual(
                [
                    "-Pandroid.testInstrumentationRunnerArguments.dayforgeJointPort=45001",
                    "-Pandroid.testInstrumentationRunnerArguments.dayforgeJointInstance="
                    + self.replica["server_instance_id"],
                    "-Pandroid.testInstrumentationRunnerArguments.dayforgeJointEpoch="
                    + self.replica["sync_epoch"],
                ],
                args,
            )
            self.assertEqual({}, self.gate.evidence)
        self.assertEqual(self.proof, self.gate.evidence["joint_backend"])
        self.assertEqual(
            [
                (
                    (
                        "joint-reverse",
                        "reverse",
                        "--no-rebind",
                        "tcp:45001",
                        "tcp:45001",
                    ),
                    {},
                ),
                (("joint-reverse-remove", "reverse", "--remove", "tcp:45001"), {}),
            ],
            self.gate.adb_command.call_args_list,
        )
        self.process.wait.assert_called_once_with(timeout=15)

    def test_body_failure_still_joins_process_and_removes_port_without_green_proof(
        self,
    ):
        with self.assertRaisesRegex(RuntimeError, "device failure"):
            with backend_for_cases(self.gate, self.expected):
                raise RuntimeError("device failure")
        self.assertEqual(0, self.process.returncode)
        self.assertEqual({}, self.gate.evidence)
        self.assertEqual(
            "joint-reverse-remove", self.gate.adb_command.call_args_list[-1].args[0]
        )

    def test_remote_or_noncanonical_endpoint_never_reaches_phone(self):
        self.url = "https://example.invalid:45001"
        with self.assertRaisesRegex(ValueError, "owned loopback"):
            with backend_for_cases(self.gate, self.expected):
                self.fail("foreign endpoint admitted")
        self.gate.adb_command.assert_not_called()

    def test_cleartext_loopback_cannot_reach_phone(self):
        self.url = "http://127.0.0.1:45001"
        with self.assertRaisesRegex(ValueError, "owned loopback"):
            with backend_for_cases(self.gate, self.expected):
                self.fail("cleartext endpoint admitted")
        self.gate.adb_command.assert_not_called()

    def test_wrong_first_release_instance_is_rejected_before_reverse(self):
        response = io.StringIO(
            json.dumps(
                self.replica
                | {
                    "protocol_version": 5,
                    "capabilities": ["dayforge_first_release_v1"],
                    "server_instance_id": "404b058e-083c-49f2-b033-6ca1a32d3dc4",
                }
            )
        )
        response.status = 200
        with patch("tools.android_joint_backend.urlopen", return_value=response):
            with self.assertRaisesRegex(ValueError, "Joint backend identity"):
                with backend_for_cases(self.gate, self.expected):
                    self.fail("wrong instance was admitted")
        self.gate.adb_command.assert_not_called()

    def test_changed_terminal_epoch_cannot_be_declared_complete(self):
        self.proof["sync_epoch"] = "b98ecae5-3fe2-4ad8-9d57-9b0b493c1749"
        with self.assertRaisesRegex(ValueError, "terminal database proof"):
            with backend_for_cases(self.gate, self.expected):
                pass
        self.assertEqual({}, self.gate.evidence)

    def test_live_timer_terminal_proof_cannot_be_declared_complete(self):
        self.proof["active_timer_count"] = 1
        with self.assertRaisesRegex(ValueError, "terminal database proof"):
            with backend_for_cases(self.gate, self.expected):
                pass
        self.assertEqual({}, self.gate.evidence)
        self.assertEqual(
            "joint-reverse-remove", self.gate.adb_command.call_args_list[-1].args[0]
        )

    def test_failed_reverse_never_removes_someone_elses_mapping(self):
        self.gate.adb_command.side_effect = ValueError("already bound")
        with self.assertRaisesRegex(ValueError, "already bound"):
            with backend_for_cases(self.gate, self.expected):
                pass
        self.gate.adb_command.assert_called_once()
        self.process.wait.assert_called_once_with(timeout=15)

    def test_timed_out_shutdown_kills_owned_group_and_removes_port_but_still_fails(
        self,
    ):
        self.process.wait.side_effect = [subprocess.TimeoutExpired("owned", 15), 0]
        with patch("tools.android_joint_backend.os.killpg") as kill:
            with self.assertRaisesRegex(ValueError, "shut down normally"):
                with backend_for_cases(self.gate, self.expected):
                    pass
            self.assertEqual(
                [((45001, signal.SIGTERM), {}), ((45001, signal.SIGKILL), {})],
                kill.call_args_list,
            )
        self.assertEqual({}, self.gate.evidence)
        self.assertEqual(
            "joint-reverse-remove", self.gate.adb_command.call_args_list[-1].args[0]
        )


class AndroidRecoveryBackendTest(OwnedHostTestCase):
    def setUp(self):
        super().setUp()
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        config = self.root / "backend/src/config.py"
        config.parent.mkdir(parents=True)
        config.write_text(
            "class Settings:\n    DATABASE_URL: str\n    JWT_SECRET_KEY: str\n    ENVIRONMENT: str\n"
        )
        self.gate = SimpleNamespace(
            repo=self.root, run=self.root, adb_command=Mock(), evidence={}
        )
        self.expected = {(JOINT_RECOVERY_CLASS, "recovery")}
        self.ready = {
            "source_url": "https://127.0.0.1:45001",
            "restored_url": "https://127.0.0.1:45002",
            **{
                key: f"7c160000-0000-4000-8000-{index:012d}"
                for index, key in enumerate(
                    (
                        "installation_id",
                        "account_id",
                        "server_instance_id",
                        "device_id",
                        "source_epoch",
                        "restored_epoch",
                    ),
                    1,
                )
            },
            "same_signing_key": True,
            "old_jwt_rejected": True,
            "wrong_owner_denied": True,
        }
        self.process = Mock(pid=45003, returncode=None)
        self.process.poll.side_effect = lambda: self.process.returncode
        self.process.wait.side_effect = self.wait
        self.corrupt_proof = False
        for target, replacement in (
            ("tools.android_joint_backend.subprocess.run", self.sync_environment),
            ("tools.android_joint_backend.subprocess.Popen", self.start),
            ("tools.android_joint_backend.os.killpg", Mock()),
            ("tools.android_joint_backend.urlopen", self.identity),
        ):
            item = patch(target, side_effect=replacement)
            item.start()
            self.addCleanup(item.stop)
        output = patch("sys.stdout", new=io.StringIO())
        output.start()
        self.addCleanup(output.stop)

    def start(self, argv, **kwargs):
        self.assertEqual(
            [
                str(self.root / "backend/.venv/bin/python"),
                "-m",
                "tests.android_replica_recovery_server",
            ],
            argv[:3],
        )
        self.assertEqual(self.root, kwargs["cwd"])
        self.assertTrue(kwargs["start_new_session"])
        self.assertEqual(
            [
                "--tls-directory",
                str(self.root / "android/app/build/first-release-test-tls/host"),
                "--directory",
            ],
            argv[3:-1],
        )
        self.directory = Path(argv[-1])
        self.directory.mkdir()
        (self.directory / "ready.json").write_text(json.dumps(self.ready))
        return self.process

    def identity(self, url, *, timeout, context):
        self.assertIs(context, self.context)
        name = "source" if ":45001/" in url else "restored"
        response = io.StringIO(
            json.dumps(
                {
                    "protocol_version": 5,
                    "server_instance_id": self.ready["server_instance_id"],
                    "capabilities": ["dayforge_first_release_v1"],
                    "sync_epoch": self.ready[name + "_epoch"],
                }
            )
        )
        response.status = 200
        return response

    def wait(self, timeout):
        self.assertEqual(15, timeout)
        self.process.returncode = 0
        proof = self.ready | {"backup_stopped": True}
        for name in ("source", "restored"):
            proof[name] = {
                "valid": True,
                "active_timer_count": 0,
                "protocol_version": 5,
                "server_instance_id": self.ready["server_instance_id"],
                "sync_epoch": self.ready[name + "_epoch"],
                "device_id": self.ready["device_id"],
                "post_recovery_metric_count": 1 if name == "restored" else 0,
                "post_recovery_metric_name": "Recovery new metric"
                if name == "restored"
                else None,
            }
        if self.corrupt_proof:
            proof["restored"]["sync_epoch"] = self.ready["source_epoch"]
        (self.directory / "complete.json").write_text(json.dumps(proof))
        return 0

    def test_two_owned_ports_are_independent_and_args_are_public_metadata_only(self):
        with backend_for_cases(self.gate, self.expected) as args:
            self.assertEqual(
                [
                    "-Pandroid.testInstrumentationRunnerArguments.dayforgeRecoverySourcePort=45001",
                    "-Pandroid.testInstrumentationRunnerArguments.dayforgeRecoveryRestoredPort=45002",
                    "-Pandroid.testInstrumentationRunnerArguments.dayforgeRecoveryInstallationId="
                    + self.ready["installation_id"],
                    "-Pandroid.testInstrumentationRunnerArguments.dayforgeRecoveryInstance="
                    + self.ready["server_instance_id"],
                    "-Pandroid.testInstrumentationRunnerArguments.dayforgeRecoverySourceEpoch="
                    + self.ready["source_epoch"],
                    "-Pandroid.testInstrumentationRunnerArguments.dayforgeRecoveryRestoredEpoch="
                    + self.ready["restored_epoch"],
                ],
                args,
            )
            self.assertEqual({}, self.gate.evidence)
        self.assertTrue(self.gate.evidence["recovery_backend"]["backup_stopped"])
        self.assertEqual(
            [
                (
                    "recovery-reverse-source",
                    "reverse",
                    "--no-rebind",
                    "tcp:45001",
                    "tcp:45001",
                ),
                (
                    "recovery-reverse-restored",
                    "reverse",
                    "--no-rebind",
                    "tcp:45002",
                    "tcp:45002",
                ),
                (
                    "recovery-reverse-remove-restored",
                    "reverse",
                    "--remove",
                    "tcp:45002",
                ),
                ("recovery-reverse-remove-source", "reverse", "--remove", "tcp:45001"),
            ],
            [call.args for call in self.gate.adb_command.call_args_list],
        )

    def test_second_reverse_failure_only_removes_first_owned_mapping(self):
        self.gate.adb_command.side_effect = [None, ValueError("already bound"), None]
        with self.assertRaisesRegex(ValueError, "already bound"):
            with backend_for_cases(self.gate, self.expected):
                self.fail("second reverse was not acquired")
        self.assertEqual(
            ("recovery-reverse-remove-source", "reverse", "--remove", "tcp:45001"),
            self.gate.adb_command.call_args_list[-1].args,
        )
        self.assertEqual(3, self.gate.adb_command.call_count)
        self.assertEqual({}, self.gate.evidence)

    def test_cleanup_failure_still_attempts_both_owned_ports(self):
        self.gate.adb_command.side_effect = [
            None,
            None,
            ValueError("USB disconnect"),
            None,
        ]
        with self.assertRaisesRegex(ValueError, "cleanup failed"):
            with backend_for_cases(self.gate, self.expected):
                pass
        self.assertEqual(
            "recovery-reverse-remove-source",
            self.gate.adb_command.call_args_list[-1].args[0],
        )
        self.assertEqual({}, self.gate.evidence)

    def test_unrotated_identity_never_reaches_phone(self):
        self.ready["restored_epoch"] = self.ready["source_epoch"]
        with self.assertRaisesRegex(ValueError, "rotate"):
            with backend_for_cases(self.gate, self.expected):
                self.fail("same epoch accepted")
        self.gate.adb_command.assert_not_called()

    def test_foreign_endpoint_never_reaches_phone(self):
        self.ready["restored_url"] = "https://example.invalid"
        with self.assertRaisesRegex(ValueError, "owned loopback"):
            with backend_for_cases(self.gate, self.expected):
                self.fail("foreign peer accepted")
        self.gate.adb_command.assert_not_called()

    def test_duplicate_endpoint_never_reaches_phone(self):
        self.ready["restored_url"] = self.ready["source_url"]
        with self.assertRaisesRegex(ValueError, "distinct owned ports"):
            with backend_for_cases(self.gate, self.expected):
                self.fail("duplicate peer accepted")
        self.gate.adb_command.assert_not_called()

    def test_noncanonical_identity_never_reaches_phone(self):
        self.ready["installation_id"] = self.ready["installation_id"].upper()
        with self.assertRaisesRegex(ValueError, "canonical UUID"):
            with backend_for_cases(self.gate, self.expected):
                self.fail("invalid identity accepted")
        self.gate.adb_command.assert_not_called()

    def test_live_identity_mismatch_never_reaches_phone(self):
        response = io.StringIO('{"protocol_version":4}')
        response.status = 200
        with patch("tools.android_joint_backend.urlopen", return_value=response):
            with self.assertRaisesRegex(ValueError, "HTTP identity mismatch"):
                with backend_for_cases(self.gate, self.expected):
                    self.fail("changed live identity accepted")
        self.gate.adb_command.assert_not_called()

    def test_changed_terminal_epoch_does_not_publish_success(self):
        self.corrupt_proof = True
        with self.assertRaisesRegex(ValueError, "terminal database proof"):
            with backend_for_cases(self.gate, self.expected):
                pass
        self.assertEqual({}, self.gate.evidence)

    def test_body_failure_cleans_both_mappings_without_success_receipt(self):
        with self.assertRaisesRegex(RuntimeError, "Android failure"):
            with backend_for_cases(self.gate, self.expected):
                raise RuntimeError("Android failure")
        self.assertEqual(4, self.gate.adb_command.call_count)
        self.assertEqual({}, self.gate.evidence)
