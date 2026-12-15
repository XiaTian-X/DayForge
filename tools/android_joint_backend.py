"""Real, owned temporary FastAPI peer for the explicitly discovered joint class."""

import ast
from collections import Counter
import contextlib
import hashlib
import json
import os
import re
import secrets
import signal
import ssl
import sqlite3
import subprocess
import time
from urllib.request import urlopen
from uuid import UUID


JOINT_ARGUMENT_NAMES = frozenset(
    {
        "dayforgeJointPort",
        "dayforgeConfigStageContract",
        "dayforgeJointInstance",
        "dayforgeJointEpoch",
        "dayforgeRecoverySourcePort",
        "dayforgeRecoveryRestoredPort",
        "dayforgeRecoveryInstallationId",
        "dayforgeRecoveryInstance",
        "dayforgeRecoverySourceEpoch",
        "dayforgeRecoveryRestoredEpoch",
    }
)
JOINT_CLASS = "com.dayforge.data.repository.RealBackendJointTest"
JOINT_CONFIG_PHASE_CLASS = "com.dayforge.data.repository.RealBackendConfigPhasesTest"
CONFIG_PHASE_METHODS = (
    "phase1PublishSourceStructures",
    "phase2PublishFactsAndExport",
    "phase3ConfirmReplacementAndMaterials",
    "phase4AcceptAndVerifyReplacement",
)
CONFIG_PHASE_CASES = frozenset((JOINT_CONFIG_PHASE_CLASS, name) for name in CONFIG_PHASE_METHODS)
DIRECT_SENDER_PHASE_CLASS = "com.dayforge.data.repository.NextConfigDirectSenderPhasesTest"
DIRECT_SENDER_PHASE_CASES = frozenset((DIRECT_SENDER_PHASE_CLASS, name) for name in (
    "phase1CreateOriginalGroup", "phase2AcceptDeletionPrerequisites", "phase3VerifyGoalCreates",
    "phase4VerifyFirstThreeActivityCreates", "phase5VerifyLastThreeActivityCreates", "phase6VerifyLinkCreates",
    "phase7ReplayOriginalAckAgainstLaterGroup",
))
CONFIG_PHASE_GROUPS = {
    JOINT_CONFIG_PHASE_CLASS: (CONFIG_PHASE_CASES, "All four configuration phases", "config-phases-discovery.json"),
    DIRECT_SENDER_PHASE_CLASS: (DIRECT_SENDER_PHASE_CASES, "All seven direct sender phases", "direct-sender-phases-discovery.json"),
}
CONFIG_PHASE_ARGUMENT = "-Pandroid.testInstrumentationRunnerArguments.dayforgeConfigStageContract=1"
JOINT_MATERIAL_CLASS = "com.dayforge.data.repository.RealBackendMaterialJointTest"
JOINT_SCHEDULER_CLASS = "com.dayforge.data.repository.RealBackendSchedulerJointTest"
JOINT_RECOVERY_401_CLASS = (
    "com.dayforge.ui.screens.recovery.ReplicaRecoveryPreviewHostTest"
)
JOINT_RECOVERY_CLASS = (
    "com.dayforge.data.repository.RealBackendReplicaRecoveryJointTest"
)


ORDINARY_JOINT_CLASSES = frozenset({
    JOINT_CLASS, JOINT_CONFIG_PHASE_CLASS, JOINT_MATERIAL_CLASS, JOINT_SCHEDULER_CLASS, JOINT_RECOVERY_401_CLASS,
})


def config_phase_shard(partitions, *, required, phase_class=JOINT_CONFIG_PHASE_CLASS):
    expected, label, _ = CONFIG_PHASE_GROUPS[phase_class]
    return phase_members_shard(partitions, phase_class, expected, label, required=required)


def phase_members_shard(partitions, phase_class, expected, label, *, required):
    members = {
        index: {case for case in cases if case[0] == phase_class}
        for index, cases in partitions.items()
    }
    owners = [index for index, cases in members.items() if cases]
    if not required and not owners:
        return None
    if len(owners) != 1 or members[owners[0]] != expected:
        raise ValueError(f"{label} must be discovered together in one physical shard")
    return owners[0]


def validate_config_receipts(rows):
    """Terminal SQLite receipts in commit order for the dedicated synthetic account."""
    if len(rows) != 18 or len({row["operation_id"] for row in rows}) != 18:
        raise ValueError("Expected 18 distinct configuration phase receipts")
    for row in rows:
        if row["status"] != "applied" or any(str(UUID(row[key])) != row[key] for key in ("operation_id", "entity_uuid")):
            raise ValueError("Expected canonical applied configuration phase receipts")
    old, replacement = rows[:8], rows[8:]
    definitions = Counter(plan_node=3, metric=1, activity_metric_link=1)
    if (Counter(row["entity_type"] for row in old) != definitions + Counter(activity_event=2, metric_observation=1)
            or any(row["action"] != "upsert" for row in old)):
        raise ValueError("Configuration source structures or historical facts differ")
    old_ids = {(row["entity_type"], row["entity_uuid"]) for row in old if row["entity_type"] in definitions}
    deleted = {(row["entity_type"], row["entity_uuid"]) for row in replacement if row["action"] == "delete"}
    created = {(row["entity_type"], row["entity_uuid"]) for row in replacement if row["action"] == "upsert"}
    if (len({(row["entity_type"], row["entity_uuid"]) for row in old}) != 8 or len(old_ids) != 5
            or deleted != old_ids or len(created) != 5 or old_ids & created
            or Counter(kind for kind, _ in created) != definitions):
        raise ValueError("Replacement must delete the original five definitions and accept five new identities")


def verify_config_worker_cursor(run, directory, proof, *, result_directory=None):
    """Compare the pre-bootstrap Room observation with this account's independently committed change log."""
    filename = f"logcat-{JOINT_CONFIG_PHASE_CLASS}-{CONFIG_PHASE_METHODS[-1]}.txt"
    # Successful original UTP per-method output, only from the current gate's fresh scoped/shard result.
    result_dirs = ([result_directory] if result_directory is not None else
                   [run / "targeted-results", *(run / f"shard-{i}-results" for i in range(3))])
    logs = [file for path in result_dirs for file in path.glob(f"*/{filename}")]
    if len(logs) != 1 or any(p.is_symlink() for p in (logs[0], logs[0].parent, logs[0].parent.parent)):
        raise ValueError("Expected exactly one original configuration Worker UTP log")
    data = logs[0].read_bytes()
    # UTP uses Android threadtime. A quoted marker inside someone else's log or an exception has no authority.
    entries = re.findall(r"(?m)^(?:[0-9]{4}-)?[0-9]{2}-[0-9]{2}[ \t]+[0-9]{2}:[0-9]{2}:[0-9]{2}\.[0-9]+[ \t]+[0-9]+"
                         r"[ \t]+[0-9]+[ \t]+I[ \t]+ConfigCursorProof[ \t]*:[ \t]*([^\r\n]*)$",
                         data.decode("utf-8", errors="replace"))
    match = re.fullmatch(r"v1 ([0-9]+) ([0-9]+) ([0-9a-f]{64})", entries[0]) if len(entries) == 1 else None
    if match is None:
        raise ValueError("Missing, duplicate or malformed configuration Worker Room witness")
    observed_before, observed_after, observed_digest = match.groups()
    receipts = proof["config_phase_receipts"]
    validate_config_receipts(receipts)
    with contextlib.closing(sqlite3.connect((directory / "joint.sqlite").resolve().as_uri() + "?mode=ro", uri=True)) as db:
        changes = db.execute("""
            SELECT c.sequence, c.origin_operation_id, u.public_id, d.public_id, d.installation_id,
                   c.origin_user_id=u.id AND d.user_id=u.id AND o.device_id=d.id
            FROM sync_changes c JOIN users u ON u.id=c.recipient_user_id
            LEFT JOIN client_devices d ON d.id=c.origin_device_id
            LEFT JOIN sync_operations o ON o.operation_id=c.origin_operation_id AND o.user_id=u.id
            WHERE u.username=? ORDER BY c.sequence
        """, ("joint-config-phases",)).fetchall()
    original = sorted(row["operation_id"] for row in receipts[:8])
    replacement = sorted(row["operation_id"] for row in receipts[8:])
    if (len(changes) != 18 or len({row[2:5] for row in changes}) != 1 or any(row[5] != 1 for row in changes)
            or sorted(row[1] for row in changes[:8]) != original or sorted(row[1] for row in changes[8:]) != replacement):
        raise ValueError("Configuration change log diverged from the original device or operation group")
    before, after = changes[7][0], changes[-1][0]
    account, device, installation = changes[-1][2:5]
    fields = ["dayforge-config-worker-cursor-v1", account, proof["server_instance_id"], proof["sync_epoch"], device,
              installation, str(before), str(after), *original, *replacement]
    expected = hashlib.sha256("\n".join(fields).encode("utf-8")).hexdigest()
    if match.groups() != (str(before), str(after), expected):
        raise ValueError("Committed phone cursor or its source binding differs from the actual server changes")
    return {"before": int(observed_before), "after": int(observed_after), "witness_sha256": observed_digest,
            "utp_leaf": "/".join(logs[0].parts[-2:]), "utp_log_sha256": hashlib.sha256(data).hexdigest()}


def fixture_environment(repo):
    # Read field names without importing/constructing production Settings. An
    # import here could load a developer's .env or fail on deployment flags.
    backend = repo / "backend"
    tree = ast.parse((backend / "src/config.py").read_text())
    settings = next(
        item
        for item in tree.body
        if isinstance(item, ast.ClassDef) and item.name == "Settings"
    )
    names = {
        item.target.id.casefold()
        for item in settings.body
        if isinstance(item, ast.AnnAssign) and isinstance(item.target, ast.Name)
    }
    if not {"database_url", "jwt_secret_key", "environment"} <= names:
        raise ValueError("Cannot isolate backend settings for joint fixture")
    environment = {
        name: value
        for name, value in os.environ.items()
        if name.casefold() not in names
        and name.casefold() != "web_concurrency"
        and name.upper() != "UV_ENV_FILE"
        and not name.upper().startswith("UVICORN_")
    }
    environment.update(
        PYTHONPATH=str(backend),
        ENVIRONMENT="development",
        JWT_SECRET_KEY=secrets.token_urlsafe(48),
        UV_PROJECT_ENVIRONMENT=str(backend / ".venv"),
    )
    return environment


@contextlib.contextmanager
def _ordinary_backend_for_cases(gate, expected):
    phase_cases = {case for case in expected if case[0] == JOINT_CONFIG_PHASE_CLASS}
    if phase_cases and phase_cases != CONFIG_PHASE_CASES:
        raise ValueError("The complete four configuration phases must share one owned peer")
    if not any(name in ORDINARY_JOINT_CLASSES for name, _ in expected):
        yield []
        return
    if phase_cases:
        # The class rule owns its resources until teardown completes. The shared host
        # service and APK setup have separate run-level budgets.
        budget = {
            "methods": list(CONFIG_PHASE_METHODS),
            "phase_seconds": 150,
            "replacement_worker_seconds": 90,
            "class_seconds_including_setup_handoffs_and_cleanup": 630,
        }
        with (gate.run / "config-phases-budget.json").open("x") as stream:
            json.dump(budget, stream, indent=2)
    tls_directory = gate.repo / "android/app/build/first-release-test-tls/host"
    context = ssl.create_default_context(cafile=tls_directory / "ca.pem")
    directory = gate.run / "joint-backend"
    log = gate.run / "joint-backend-process.log"
    from backend.tests.owned_android_host import start_owned_host

    with log.open("x") as output:
        deadline = time.monotonic() + 45
        process = start_owned_host(
            gate.repo / "backend",
            [
                "-m",
                "tests.android_joint_server",
                "--tls-directory",
                str(tls_directory),
                "--directory",
                str(directory),
            ],
            cwd=gate.run,
            env=fixture_environment(gate.repo),
            log=output,
            timeout=45,
        )
        port = None
        reversed_port = False
        completed = False
        try:
            if getattr(gate, "capture_companion_owners", False):
                from tools.companion_full_recovery import record_owner

                record_owner(log, process)
            while not (directory / "ready.json").exists():
                if process.poll() is not None:
                    raise ValueError(
                        f"Joint backend exited before readiness; see {log}"
                    )
                if time.monotonic() >= deadline:
                    raise ValueError(f"Joint backend readiness timeout; see {log}")
                time.sleep(0.05)
            ready = json.loads((directory / "ready.json").read_text())
            for field in ("server_instance_id", "sync_epoch"):
                if (
                    not isinstance(ready[field], str)
                    or str(UUID(ready[field])) != ready[field]
                ):
                    raise ValueError(
                        "Joint backend requires canonical replica identity"
                    )
            url = ready["url"]
            prefix = "https://127.0.0.1:"
            if not isinstance(url, str) or not url.startswith(prefix):
                raise ValueError("Joint backend must be the owned loopback endpoint")
            port = int(url.removeprefix(prefix))
            if not 1024 <= port <= 65535 or url != prefix + str(port):
                raise ValueError("Invalid joint backend port")
            with urlopen(
                url + "/api/v2/system/identity", timeout=5, context=context
            ) as response:
                identity = json.load(response)
                if (
                    response.status != 200
                    or identity["protocol_version"] != 5
                    or "dayforge_first_release_v1" not in identity["capabilities"]
                    or identity["server_instance_id"] != ready["server_instance_id"]
                    or identity["sync_epoch"] != ready["sync_epoch"]
                ):
                    raise ValueError("Joint backend identity is not actual v5")
            # Never replace another reverse mapping or remove-all on the phone.
            gate.adb_command(
                "joint-reverse", "reverse", "--no-rebind", f"tcp:{port}", f"tcp:{port}"
            )
            reversed_port = True
            print(
                "Owned real FastAPI backend ready for isolated physical joint tests.",
                flush=True,
            )
            yield [
                f"-Pandroid.testInstrumentationRunnerArguments.dayforgeJointPort={port}",
                "-Pandroid.testInstrumentationRunnerArguments.dayforgeJointInstance="
                + ready["server_instance_id"],
                "-Pandroid.testInstrumentationRunnerArguments.dayforgeJointEpoch="
                + ready["sync_epoch"],
                *([CONFIG_PHASE_ARGUMENT] if phase_cases else []),
            ]
            completed = True
        finally:
            try:
                if process.poll() is None:
                    os.killpg(process.pid, signal.SIGTERM)
                try:
                    process.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    os.killpg(process.pid, signal.SIGKILL)
                    process.wait(timeout=10)
                    raise ValueError(
                        f"Joint backend did not shut down normally; see {log}"
                    )
            finally:
                if reversed_port:
                    gate.adb_command(
                        "joint-reverse-remove", "reverse", "--remove", f"tcp:{port}"
                    )
        if process.returncode != 0:
            raise ValueError(f"Joint backend failed during shutdown; see {log}")
        if completed:
            proof = json.loads((directory / "complete.json").read_text())
            if (
                proof["valid"] is not True
                or proof["active_timer_count"] != 0
                or proof["protocol_version"] != 5
                or proof["server_instance_id"] != ready["server_instance_id"]
                or proof["sync_epoch"] != ready["sync_epoch"]
            ):
                raise ValueError("Joint backend terminal database proof is missing")
            if phase_cases:
                cursor = verify_config_worker_cursor(gate.run, directory, proof,
                                                     result_directory=getattr(gate, "config_phase_results", None))
                (directory / "config-worker-cursor.json").write_text(json.dumps(cursor, indent=2) + "\n")
            gate.evidence["joint_backend"] = proof


def _loopback_port(url):
    prefix = "https://127.0.0.1:"
    if not isinstance(url, str) or not url.startswith(prefix):
        raise ValueError("Recovery peer must be the owned loopback endpoint")
    port = int(url.removeprefix(prefix))
    if not 1024 <= port <= 65535 or url != prefix + str(port):
        raise ValueError("Invalid recovery peer port")
    return port


def _recovery_identity(ready):
    for key in (
        "installation_id",
        "account_id",
        "server_instance_id",
        "device_id",
        "source_epoch",
        "restored_epoch",
    ):
        value = ready[key]
        if not isinstance(value, str) or str(UUID(value)) != value:
            raise ValueError("Recovery peer identity must be a canonical UUID")
    if ready["source_epoch"] == ready["restored_epoch"]:
        raise ValueError("Recovery peer did not rotate the restored epoch")
    for flag in ("same_signing_key", "old_jwt_rejected", "wrong_owner_denied"):
        if ready[flag] is not True:
            raise ValueError("Recovery peer setup proof is incomplete")


@contextlib.contextmanager
def _recovery_backend_for_cases(gate, expected):
    if not any(name == JOINT_RECOVERY_CLASS for name, _ in expected):
        yield []
        return
    tls_directory = gate.repo / "android/app/build/first-release-test-tls/host"
    context = ssl.create_default_context(cafile=tls_directory / "ca.pem")
    directory = gate.run / "recovery-backend"
    log = gate.run / "recovery-backend-process.log"
    from backend.tests.owned_android_host import start_owned_host

    with log.open("x") as output:
        deadline = time.monotonic() + 90
        process = start_owned_host(
            gate.repo / "backend",
            [
                "-m",
                "tests.android_replica_recovery_server",
                "--tls-directory",
                str(tls_directory),
                "--directory",
                str(directory),
            ],
            cwd=gate.run,
            env=fixture_environment(gate.repo),
            log=output,
            timeout=90,
        )
        owned_ports = []
        completed = False
        try:
            if getattr(gate, "capture_companion_owners", False):
                from tools.companion_full_recovery import record_owner

                record_owner(log, process)
            while not (directory / "ready.json").exists():
                if process.poll() is not None:
                    raise ValueError(
                        f"Recovery backend exited before readiness; see {log}"
                    )
                if time.monotonic() >= deadline:
                    raise ValueError(f"Recovery backend readiness timeout; see {log}")
                time.sleep(0.05)
            ready = json.loads((directory / "ready.json").read_text())
            _recovery_identity(ready)
            ports = [
                _loopback_port(ready[name + "_url"]) for name in ("source", "restored")
            ]
            if ports[0] == ports[1]:
                raise ValueError("Recovery peers require distinct owned ports")
            for name, port in zip(("source", "restored"), ports):
                with urlopen(
                    ready[name + "_url"] + "/api/v2/system/identity",
                    timeout=5,
                    context=context,
                ) as response:
                    identity = json.load(response)
                    if (
                        response.status != 200
                        or identity["protocol_version"] != 5
                        or "dayforge_first_release_v1" not in identity["capabilities"]
                        or identity["server_instance_id"] != ready["server_instance_id"]
                        or identity["sync_epoch"] != ready[name + "_epoch"]
                    ):
                        raise ValueError("Recovery peer HTTP identity mismatch")
                gate.adb_command(
                    "recovery-reverse-" + name,
                    "reverse",
                    "--no-rebind",
                    f"tcp:{port}",
                    f"tcp:{port}",
                )
                owned_ports.append((name, port))
            print(
                "Owned stopped-backup/restore FastAPI peers ready for physical recovery tests.",
                flush=True,
            )
            yield [
                f"-Pandroid.testInstrumentationRunnerArguments.dayforgeRecoverySourcePort={ports[0]}",
                f"-Pandroid.testInstrumentationRunnerArguments.dayforgeRecoveryRestoredPort={ports[1]}",
                "-Pandroid.testInstrumentationRunnerArguments.dayforgeRecoveryInstallationId="
                + ready["installation_id"],
                "-Pandroid.testInstrumentationRunnerArguments.dayforgeRecoveryInstance="
                + ready["server_instance_id"],
                "-Pandroid.testInstrumentationRunnerArguments.dayforgeRecoverySourceEpoch="
                + ready["source_epoch"],
                "-Pandroid.testInstrumentationRunnerArguments.dayforgeRecoveryRestoredEpoch="
                + ready["restored_epoch"],
            ]
            completed = True
        finally:
            try:
                if process.poll() is None:
                    os.killpg(process.pid, signal.SIGTERM)
                try:
                    process.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    os.killpg(process.pid, signal.SIGKILL)
                    process.wait(timeout=10)
                    raise ValueError(
                        f"Recovery backend did not shut down normally; see {log}"
                    )
            finally:
                failures = []
                for name, port in reversed(owned_ports):
                    try:
                        gate.adb_command(
                            "recovery-reverse-remove-" + name,
                            "reverse",
                            "--remove",
                            f"tcp:{port}",
                        )
                    except Exception as error:
                        failures.append(error)
                if failures:
                    raise ValueError("Recovery reverse cleanup failed") from failures[0]
        if process.returncode != 0:
            raise ValueError(f"Recovery backend failed during shutdown; see {log}")
        if completed:
            proof = json.loads((directory / "complete.json").read_text())
            if (
                any(proof.get(key) != value for key, value in ready.items())
                or proof.get("backup_stopped") is not True
            ):
                raise ValueError("Recovery terminal identity proof is missing")
            for name in ("source", "restored"):
                inspected = proof[name]
                if (
                    inspected["valid"] is not True
                    or inspected["active_timer_count"] != 0
                    or inspected["protocol_version"] != 5
                    or inspected["server_instance_id"] != ready["server_instance_id"]
                    or inspected["sync_epoch"] != ready[name + "_epoch"]
                    or inspected["device_id"] != ready["device_id"]
                    or inspected["post_recovery_metric_count"]
                    != (1 if name == "restored" else 0)
                    or inspected["post_recovery_metric_name"]
                    != ("Recovery new metric" if name == "restored" else None)
                ):
                    raise ValueError("Recovery terminal database proof is missing")
            gate.evidence["recovery_backend"] = proof


@contextlib.contextmanager
def backend_for_cases(gate, expected):
    with contextlib.ExitStack() as stack:
        ordinary = stack.enter_context(_ordinary_backend_for_cases(gate, expected))
        recovery = stack.enter_context(_recovery_backend_for_cases(gate, expected))
        yield ordinary + recovery
