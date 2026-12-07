"""Hosted-CI-only container rehearsal, with isolated synthetic data and no publishing.

The probe is streamed into the image's Python runtime. It uses the shared wire
fixtures, including a synthetic offline timer command history, not device timing.
"""

import argparse
import hashlib
import json
import os
import secrets
import sqlite3
import subprocess
import sys
import time
from contextlib import closing
from pathlib import Path
from uuid import UUID, uuid4


DATABASE = "/app/data/dayforge-ci.sqlite"
ASSET_ROOT = "/app/data/assets"
BACKUPS = "/app/backups"
RESTORED_COMMAND = "90000000-0000-4000-8000-000000000100"
MARKER = "90000000-0000-4000-8000-000000000099"


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def require_hosted_ci(environment):
    require(
        environment.get("GITHUB_ACTIONS") == "true"
        and environment.get("RUNNER_ENVIRONMENT") == "github-hosted",
        "Container verification runs only on GitHub-hosted CI, not this development device",
    )


def require_statuses(response, expected, count):
    require(
        [item["status"] for item in response["results"]] == [expected] * count,
        "Unexpected operation acknowledgements",
    )


def compare_restored(before, after):
    require(before["tables"] == after["tables"], "Restored table content changed")
    require(before["identity"] == after["identity"], "Server identity changed")
    require(before["epoch"] != after["epoch"], "Restore did not rotate sync epoch")


def verify_png_vectors(path):
    """Exercise the installed native PNG decoder, not merely dependency installation."""
    import base64
    from io import BytesIO

    from PIL import Image
    from src.appearance.png import inspect_png
    from src.appearance.png_structure import PngValidationError
    from src.v2.appearance import IconBlob

    cases = json.loads(path.read_text())
    require(bool(cases), "Missing PNG vectors")
    for case in cases:
        data = base64.b64decode(case["png"], validate=True)
        expected = IconBlob(
            sha256=hashlib.sha256(data).hexdigest(),
            byte_length=len(data),
            media_type="image/png",
            width=case["width"],
            height=case["height"],
        )
        if "error" in case:
            try:
                inspect_png(data, expected)
            except PngValidationError as error:
                require(str(error) == case["error"], "Unexpected PNG rejection")
            else:
                raise RuntimeError("Invalid PNG accepted")
        else:
            inspected = inspect_png(data, expected)
            require(
                (inspected.width, inspected.height) == (case["width"], case["height"]),
                "PNG dimensions changed",
            )
            with Image.open(BytesIO(data), formats=("PNG",)) as decoded:
                decoded.load()
                with decoded.convert("RGBA") as pixels:
                    require(
                        pixels.tobytes() == bytes(case["rgba"]), "PNG pixels changed"
                    )


def database_snapshot(database=DATABASE):
    with closing(sqlite3.connect(f"file:{database}?mode=ro", uri=True)) as db:
        db.execute("BEGIN")
        require(
            db.execute("PRAGMA integrity_check").fetchall() == [("ok",)],
            "Integrity failed",
        )
        require(
            not db.execute("PRAGMA foreign_key_check").fetchall(), "Foreign keys failed"
        )
        tables = {}
        for (name,) in db.execute(
            "SELECT name FROM sqlite_master WHERE type='table' ORDER BY name"
        ):
            if name.startswith("sqlite_"):
                continue
            # The only deliberately changed field on normal restore is sync_epoch.
            columns = [row[1] for row in db.execute(f'PRAGMA table_info("{name}")')]
            if name == "server_instances":
                columns.remove("sync_epoch")
            selected = ",".join(
                '"' + column.replace('"', '""') + '"' for column in columns
            )
            rows = sorted(
                json.dumps(row, default=str)
                for row in db.execute(f'SELECT {selected} FROM "{name}"')
            )
            tables[name] = {
                "rows": len(rows),
                "sha256": hashlib.sha256("\n".join(rows).encode()).hexdigest(),
            }
        identity, epoch = db.execute(
            "SELECT instance_uuid, sync_epoch FROM server_instances WHERE id=1"
        ).fetchone()
        return {"tables": tables, "identity": identity, "epoch": epoch}


def digest(value):
    return hashlib.sha256(
        json.dumps(value, sort_keys=True, separators=(",", ":")).encode()
    ).hexdigest()


def http_probe(
    stage, client, username, password, journey_path, database, baseline=None
):
    from sync_acceptance_fixture import (
        AcceptanceClient,
        Replica,
        check_activity_payload,
        fixture_batch,
    )

    client.confirm_replica()
    login = client.login(username, password)
    token = login["access_token"]
    device = client.register_device(token, "container-ci")
    fixtures = json.loads(journey_path.read_text())
    push, timer = fixtures["push"], fixtures["timer"]
    batches = [
        ("/api/v2/sync/rounds/push", push, 7),
        ("/api/v2/timers/rounds/commands", timer, 4),
    ]
    for _, body, _ in batches:
        body["device_id"] = device

    def submit(path, body, owner=client, expected=(200,)):
        return owner.request(
            "POST", path, token=token, scoped=True, payload=body, expected=expected
        )

    def write_marker(identity, title):
        operation = {
            "operation_id": identity,
            "entity_type": "plan_node",
            "entity_uuid": identity,
            "action": "upsert",
            "base_revision": None,
            "payload": check_activity_payload(title),
        }
        body = fixture_batch(device, [operation], {identity})
        first = submit(batches[0][0], body)
        require_statuses(first, "applied", 1)
        replay = submit(batches[0][0], body)
        require(
            replay["results"] == [first["results"][0] | {"status": "already_applied"}],
            "New command was not replayed exactly",
        )

    if stage == "mutate":
        write_marker(MARKER, "After backup")
        return None

    captured = {
        "device": device,
        "instance": client.replica.instance,
        "epoch": client.replica.epoch,
        "body_sha256": [digest(body) for _, body, _ in batches],
    }
    if stage == "verify":
        require(
            baseline is not None
            and all(
                baseline[key] == captured[key]
                for key in ("device", "instance", "body_sha256")
            )
            and baseline["epoch"] != captured["epoch"],
            "Original replica or frozen request changed",
        )
        old = AcceptanceClient(
            client.base_url,
            ssl_context=client.ssl_context,
            replica=Replica(baseline["instance"], baseline["epoch"]),
        )
        before_reject = database_snapshot(database)
        for path, body, count in batches:
            denial = submit(path, body, old, (409,))
            require(
                denial["detail"]["code"] == "SYNC_EPOCH_MISMATCH",
                "Old epoch was admitted",
            )
            # An old command must not acquire a new receipt even if its body is
            # replayed through a client that has already accepted the new epoch.
            rejected = submit(path, body)
            code = (
                "COMMAND_ID_REUSED" if path == batches[1][0] else "OPERATION_ID_REUSED"
            )
            require(
                len(rejected["results"]) == count
                and all(item["error_code"] == code for item in rejected["results"]),
                "Frozen commands were reassigned across recovery epochs",
            )
        after_reject = database_snapshot(database)
        for table in (
            "sync_operations",
            "timer_commands",
            "sync_changes",
            "activity_events",
            "metric_observations",
        ):
            require(
                before_reject["tables"][table] == after_reject["tables"][table],
                "Rejected replay changed durable facts",
            )
    else:
        require(stage == "seed", "Unexpected HTTP probe stage")
        for path, body, count in batches:
            accepted = submit(path, body)
            require_statuses(accepted, "applied", count)
            replay = submit(path, body)
            require(
                replay["results"]
                == [
                    item | {"status": "already_applied"} for item in accepted["results"]
                ],
                "Same-epoch replay differs from original receipt",
            )

    snapshot = client.bootstrap(token, device)
    changes = snapshot["changes"]
    require(
        len(changes) == len(push["operations"]) + 1
        and {op["entity_uuid"] for op in push["operations"]}
        <= {row["entity_uuid"] for row in changes}
        and MARKER not in {row["entity_uuid"] for row in changes},
        "Post-backup record survived or fixture snapshot was incomplete",
    )
    require(
        {row["entity_type"] for row in changes}
        == {
            "plan_node",
            "metric",
            "activity_event",
            "metric_observation",
            "activity_metric_link",
        },
        "Missing entity type in HTTP bootstrap",
    )
    require(
        len(snapshot["checkpoints"]) == 2
        and all(row["head"]["generation"] == 0 for row in snapshot["checkpoints"]),
        "Expected a captured initial round for each recurring activity",
    )
    session_id = timer["commands"][0]["session_id"]
    session = client.request(
        "GET",
        f"/api/v2/timers/rounds/session/{session_id}?device_id={device}&challenge_contract=1",
        token=token,
        scoped=True,
    )["session"]
    require(
        session is not None
        and session["state"] == "completed"
        and session["active_elapsed_ms"] == 60000
        and session["completed_event_id"] in {row["entity_uuid"] for row in changes},
        "Missing committed timer completion fact",
    )
    births = {row["entity_uuid"]: row["head"] for row in snapshot["births"]}
    head = timer["contexts"][0]["head"]
    require(
        births.get(session_id) == head
        and births.get(session["completed_event_id"]) == head,
        "Missing timer birth evidence",
    )
    stored = database_snapshot(database)
    for name in (
        "users",
        "client_devices",
        "plan_nodes",
        "tracked_metrics",
        "activity_events",
        "metric_observations",
        "activity_metric_links_v2",
        "timer_sessions",
        "timer_segments",
        "timer_commands",
        "duration_day_allocations",
        "sync_operations",
        "sync_changes",
        "entity_revision_snapshots",
    ):
        require(stored["tables"][name]["rows"] > 0, f"Empty fixture table: {name}")
    if stage == "verify":
        write_marker(RESTORED_COMMAND, "Committed after recovery")
        changes = client.bootstrap(token, device)["changes"]
        require(
            sum(row["entity_uuid"] == RESTORED_COMMAND for row in changes) == 1,
            "New epoch command missing",
        )
    return captured


def probe(stage):
    if stage == "png":
        verify_png_vectors(Path("/ci-contracts/next/png.json"))
        return
    if stage == "snapshot":
        print(json.dumps(database_snapshot()))
        return
    if stage in {"backup-path", "corrupt-backup"}:
        import shutil

        backups = list(Path(BACKUPS).glob("dayforge-*.db"))
        require(len(backups) == 1, "Expected one manual backup")
        source = backups[0]
        if stage == "backup-path":
            print(source)
            return
        target = Path(BACKUPS) / "corrupt" / source.name
        target.parent.mkdir()
        shutil.copy2(source, target)
        shutil.copy2(str(source) + ".manifest.json", str(target) + ".manifest.json")
        with target.open("ab") as output:
            output.write(b"intentional CI checksum fault")
        print(target)
        return
    sys.path.insert(0, "/ci-scripts")
    from sync_acceptance_fixture import AcceptanceClient, Replica

    client = AcceptanceClient(
        "http://127.0.0.1:8000",
        replica=Replica(
            os.environ["DAYFORGE_EXPECTED_INSTANCE_ID"],
            os.environ["DAYFORGE_EXPECTED_SYNC_EPOCH"],
        ),
    )
    if stage == "health":
        require(client.request("GET", "/health") == {"status": "ok"}, "Health failed")
        client.confirm_replica()
        require(os.getuid() != 0, "Runtime must be non-root")
        return
    proof = http_probe(
        stage,
        client,
        os.environ["ADMIN_USERNAME"],
        os.environ["ADMIN_PASSWORD"],
        Path("/ci-contracts/next/first-release-journey.json"),
        DATABASE,
        json.loads(os.environ["DAYFORGE_CI_CAPTURE"]) if stage == "verify" else None,
    )
    if proof is not None:
        print(json.dumps(proof))


def run(image):
    require_hosted_ci(os.environ)
    require(
        image.startswith("sha256:") and len(image) == 71, "Use a locally built image ID"
    )
    root = Path(__file__).resolve().parents[1]
    name = "dayforge-ci-" + uuid4().hex
    volume = name + "-data"
    backup_volume = name + "-backups"
    environment = dict(
        os.environ,
        JWT_SECRET_KEY=secrets.token_hex(32),
        ADMIN_USERNAME="container_admin",
        ADMIN_PASSWORD="Ci-" + secrets.token_hex(16),
    )
    for variable in (
        "DAYFORGE_EXPECTED_INSTANCE_ID",
        "DAYFORGE_EXPECTED_SYNC_EPOCH",
        "DAYFORGE_CI_CAPTURE",
    ):
        environment.pop(variable, None)
    source = Path(__file__).read_text()
    common = [
        "--network",
        "none",
        "--mount",
        f"type=volume,src={volume},dst=/app/data",
        "--mount",
        f"type=volume,src={backup_volume},dst={BACKUPS}",
        "--mount",
        f"type=bind,src={root / 'backend/scripts'},dst=/ci-scripts,readonly",
        "--mount",
        f"type=bind,src={root / 'contracts'},dst=/ci-contracts,readonly",
        "-e",
        "JWT_SECRET_KEY",
        "-e",
        f"ASSET_ROOT={ASSET_ROOT}",
        "-e",
        "DAYFORGE_EXPECTED_INSTANCE_ID",
        "-e",
        "DAYFORGE_EXPECTED_SYNC_EPOCH",
        "-e",
        "ENVIRONMENT=production",
        "-e",
        f"SQLITE_DB_PATH={DATABASE}",
    ]

    def docker(*args, input=None, expected=0, error_contains=None):
        result = subprocess.run(
            ["docker", *args],
            input=input,
            text=True,
            capture_output=True,
            env=environment,
            timeout=120,
            check=False,
        )
        if (expected == 0 and result.returncode != 0) or (
            expected != 0 and result.returncode == 0
        ):
            # Do not echo environment, auth responses or database contents to public logs.
            diagnostic = result.stderr[-3000:]
            for key in ("JWT_SECRET_KEY", "ADMIN_PASSWORD"):
                diagnostic = diagnostic.replace(environment[key], "[redacted]")
            raise RuntimeError(
                f"Container command failed: {args[0]} (exit {result.returncode}): {diagnostic}"
            )
        if error_contains is not None:
            require(
                error_contains in result.stdout + result.stderr,
                "Failure was not the injected fault",
            )
        return result.stdout.strip()

    def inside(stage, online=False):
        if online:
            return docker(
                "exec",
                "-i",
                "-e",
                "ADMIN_USERNAME",
                "-e",
                "ADMIN_PASSWORD",
                *(["-e", "DAYFORGE_CI_CAPTURE"] if stage == "verify" else []),
                name,
                "python",
                "-",
                "--probe",
                stage,
                input=source,
            )
        return docker(
            "run",
            "--rm",
            "-i",
            *common,
            image,
            "python",
            "-",
            "--probe",
            stage,
            input=source,
        )

    def cli(command, *args, expected=0, error_contains=None):
        return docker(
            "run",
            "--rm",
            *common,
            *(
                ["-e", "ADMIN_USERNAME", "-e", "ADMIN_PASSWORD"]
                if command == "sqlite-first-install"
                else []
            ),
            image,
            "python",
            "-m",
            "src.storage.cli",
            command,
            "--database",
            DATABASE,
            "--asset-root",
            ASSET_ROOT,
            *args,
            expected=expected,
            error_contains=error_contains,
        )

    def ready():
        for _ in range(30):
            try:
                inside("health", online=True)
                return
            except RuntimeError:
                time.sleep(1)
        raise RuntimeError("Container never became ready")

    created_volumes = []
    try:
        for target in (volume, backup_volume):
            docker(
                "volume", "create", "--label", "dayforge.scope=ci-verification", target
            )
            created_volumes.append(target)
        # The hosted runner retains the trusted receipt outside both volumes.
        # Restart can only use this captured identity or a verified restore receipt.
        identity = json.loads(cli("sqlite-first-install"))
        require(identity["protocol_version"] == 5, "Installer did not establish V5")
        instance, epoch = identity["server_instance_id"], identity["sync_epoch"]
        require(
            str(UUID(instance)) == instance and str(UUID(epoch)) == epoch,
            "Invalid installation receipt",
        )
        environment["DAYFORGE_EXPECTED_INSTANCE_ID"] = instance
        environment["DAYFORGE_EXPECTED_SYNC_EPOCH"] = epoch
        cli(
            "sqlite-verify-startup",
            "--expected-instance",
            instance,
            "--expected-epoch",
            epoch,
        )
        docker("run", "--detach", "--name", name, *common, image)
        ready()
        inside("png", online=True)
        captured = json.loads(inside("seed", online=True))
        require(
            captured["instance"] == instance and captured["epoch"] == epoch,
            "Seed used another replica",
        )
        environment["DAYFORGE_CI_CAPTURE"] = json.dumps(captured)
        docker("stop", name)
        before = json.loads(inside("snapshot"))
        cli("sqlite-verify")
        cli("sqlite-backup", "--backup-dir", BACKUPS, "--kind", "manual")
        backup = inside("backup-path")
        docker("start", name)
        ready()
        inside("mutate", online=True)
        docker("stop", name)
        changed = json.loads(inside("snapshot"))
        require(changed["tables"] != before["tables"], "Mutation did not persist")
        corrupt = inside("corrupt-backup")
        cli(
            "sqlite-restore",
            "--backup-file",
            corrupt,
            "--expected-instance",
            instance,
            "--safety-backup-dir",
            BACKUPS,
            expected=1,
            error_contains="backup checksum mismatch",
        )
        require(
            json.loads(inside("snapshot")) == changed,
            "Failed restore changed live database",
        )
        docker(
            "run",
            "--rm",
            *common,
            image,
            "alembic",
            "upgrade",
            "ci_invalid_revision",
            expected=1,
            error_contains="Can't locate revision identified by 'ci_invalid_revision'",
        )
        require(
            json.loads(inside("snapshot")) == changed,
            "Rejected upgrade changed live database",
        )
        receipt = cli(
            "sqlite-restore",
            "--backup-file",
            backup,
            "--expected-instance",
            instance,
            "--safety-backup-dir",
            BACKUPS,
        )
        epochs = [
            line.removeprefix("sync_epoch=")
            for line in receipt.splitlines()
            if line.startswith("sync_epoch=")
        ]
        require(
            len(epochs) == 1
            and str(UUID(epochs[0])) == epochs[0]
            and epochs[0] != epoch,
            "Missing, ambiguous or unchanged restore epoch",
        )
        after = json.loads(inside("snapshot"))
        compare_restored(before, after)
        require(
            after["identity"] == instance and after["epoch"] == epochs[0],
            "Restored target differs from receipt",
        )
        cli("sqlite-verify")
        cli(
            "sqlite-verify-startup",
            "--expected-instance",
            instance,
            "--expected-epoch",
            epoch,
            expected=1,
            error_contains="recovery epoch mismatch",
        )
        cli(
            "sqlite-verify-startup",
            "--expected-instance",
            instance,
            "--expected-epoch",
            epochs[0],
        )
        docker("rm", name)
        environment["DAYFORGE_EXPECTED_SYNC_EPOCH"] = epochs[0]
        docker("run", "--detach", "--name", name, *common, image)
        ready()
        inside("verify", online=True)
        print(
            "PASS: native PNG decoding, non-root startup, first-release initialization, five-entity round sync, timer replay, backup, rejected corruption/upgrade, recovery and stale epoch rejection"
        )
    finally:
        subprocess.run(
            ["docker", "rm", "-f", name], capture_output=True, timeout=30, check=False
        )
        if created_volumes:
            subprocess.run(
                ["docker", "volume", "rm", *created_volumes],
                check=True,
                capture_output=True,
                timeout=30,
            )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument("--image")
    group.add_argument(
        "--probe",
        choices=(
            "health",
            "png",
            "seed",
            "verify",
            "mutate",
            "snapshot",
            "backup-path",
            "corrupt-backup",
        ),
    )
    args = parser.parse_args()
    if args.probe:
        probe(args.probe)
    else:
        run(args.image)
