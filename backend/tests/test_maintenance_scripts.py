"""Shell argv/control flow with an isolated executable, never a Docker daemon.

Local and hosted runs use only the executable created in the temporary directory.
The stub records calls and injects exit/signal boundaries; real container recovery
is separately required on both native CI architectures.
"""

import json
import os
from pathlib import Path
import subprocess
import sys

import pytest


INSTANCE = "c4d109ca-76f0-434b-a60c-da37205556ef"
CID = "a" * 64
OTHER_CID = "b" * 64
EPOCH = "06a30e72-ef7b-46ed-a449-82cc149869be"
SCRIPTS = Path(__file__).resolve().parents[1] / "scripts"
COMPOSE = ["compose", "-f", str(SCRIPTS.parent / "docker-compose.yml")]
PS = [*COMPOSE, "ps", "--all", "--quiet", "--no-trunc", "backend"]
BACKUP = "dayforge-20260927T010000Z-0123456789abcdef0123456789abcdef.db"


@pytest.fixture
def invoke(tmp_path):
    binary = tmp_path / "docker"
    log = tmp_path / "calls.jsonl"
    binary.write_text(
        f"#!{sys.executable}\n"
        + r"""import json, os, re, signal, sys
from pathlib import Path
args = sys.argv[1:]
log = Path(os.environ["FAKE_CALLS"])
history = [json.loads(line) for line in log.read_text().splitlines()] if log.exists() else []
with log.open("a") as output:
    output.write(json.dumps(args) + "\n")
root = Path(os.environ["FAKE_ROOT"])
assert Path.cwd() == root
assert os.environ.get("COMPOSE_PROJECT_NAME") == os.environ.get("FAKE_PROJECT")
if args[0] == "compose":
    assert args[1:3] == ["-f", str(root / "docker-compose.yml")]
stage = next((name for name in ("ps", "inspect", "stop", "up", "sqlite-backup", "sqlite-restore",
                                 "sqlite-verify-startup", "sqlite-verify") if name in args), "unknown")
if os.environ.get("FAKE_FAILURE") == stage:
    sys.exit(42)
if os.environ.get("FAKE_SIGNAL") == stage:
    os.kill(os.getppid(), signal.SIGTERM)
if stage == "ps":
    values = json.loads(os.environ["FAKE_LISTINGS"])
    at = sum("ps" in call for call in history)
    print(values[min(at, len(values) - 1)])
elif stage == "inspect":
    assert args[:3] == ["container", "inspect", "--format"] and args[-1] == os.environ["FAKE_IDS"]
    template = args[3]
    if "com.docker.compose.project.working_dir" in template:
        assert 'index .Config.Labels "com.docker.compose.service"' in template and '"backend"' in template
        assert 'lower (index .Config.Labels "com.docker.compose.oneoff")' in template and '"false"' in template
        if os.environ["FAKE_SERVICE"] == "backend" and os.environ["FAKE_ONEOFF"].lower() == "false":
            print(os.environ["FAKE_DEPLOYMENT_DIR"] + "/")
    elif "com.docker.compose.project.config_files" in template:
        print(os.environ["FAKE_DEPLOYMENT_CONFIG"] + "/")
    elif template == "{{.State.Status}}":
        values = json.loads(os.environ["FAKE_STATES"])
        at = sum(template in call for call in history)
        print(values[min(at, len(values) - 1)])
    else:
        assert 'eq (index (split . "=") 0) "DAYFORGE_EXPECTED_INSTANCE_ID"' in template
        retained = re.search(r'eq \. "DAYFORGE_EXPECTED_INSTANCE_ID=([0-9a-f-]{36})"', template).group(1)
        assert "{{.}}" not in template and "{{json" not in template
        for value in json.loads(os.environ["FAKE_CONFIG_IDS"]):
            print("match" if value == retained else "mismatch", end="")
elif stage == "stop":
    assert args == ["container", "stop", os.environ["FAKE_IDS"]]
elif stage == "sqlite-backup":
    assert args[:3] == ["container", "exec", os.environ["FAKE_IDS"]]
elif stage == "sqlite-restore":
    print("sync_epoch=" + os.environ["FAKE_EPOCH"])
elif stage not in ("sqlite-backup", "sqlite-verify", "sqlite-verify-startup"):
    raise AssertionError("Unrecognized command")
"""
    )
    binary.chmod(0o700)
    other = tmp_path / "other project"
    other.mkdir()
    decoy = other / "docker-compose.yml"
    decoy.write_text("services: {}\n")
    (other / ".env").write_text("COMPOSE_PROJECT_NAME=wrong-project\n")

    def run(
        script,
        *args,
        failure="",
        terminate="",
        epoch=EPOCH,
        ids=CID,
        binding=(INSTANCE,),
        service="backend",
        oneoff="False",
        project="explicit-household",
        symlink=False,
        listings=None,
        states=("running", "exited", "exited"),
        directory=None,
        config_file=None,
    ):
        entry = SCRIPTS / script
        if symlink:
            named = other / "maintenance"
            named.symlink_to(entry)
            entry = named
        environment = dict(
            os.environ,
            PATH=str(tmp_path) + os.pathsep + os.environ.get("PATH", ""),
            COMPOSE_FILE=str(decoy),
            FAKE_CALLS=str(log),
            FAKE_ROOT=str(SCRIPTS.parent),
            FAKE_IDS=ids,
            FAKE_LISTINGS=json.dumps(listings if listings is not None else [ids]),
            FAKE_STATES=json.dumps(states),
            FAKE_DEPLOYMENT_DIR=str(SCRIPTS.parent if directory is None else directory),
            FAKE_DEPLOYMENT_CONFIG=str(
                SCRIPTS.parent / "docker-compose.yml"
                if config_file is None
                else config_file
            ),
            FAKE_CONFIG_IDS=json.dumps(binding),
            FAKE_SERVICE=service,
            FAKE_ONEOFF=oneoff,
            FAKE_FAILURE=failure,
            FAKE_SIGNAL=terminate,
            FAKE_EPOCH=epoch,
        )
        if project is None:
            environment.pop("COMPOSE_PROJECT_NAME", None)
            environment.pop("FAKE_PROJECT", None)
        else:
            environment["FAKE_PROJECT"] = environment["COMPOSE_PROJECT_NAME"] = project
        result = subprocess.run(
            ["/bin/sh", str(entry), *args],
            cwd=other,
            env=environment,
            capture_output=True,
            check=False,
            text=True,
            timeout=10,
        )
        calls = (
            [json.loads(line) for line in log.read_text().splitlines()]
            if log.exists()
            else []
        )
        return result, calls

    return run


@pytest.mark.parametrize(
    "root", [None, "/app/data/assets", "/app/data/icon space;$(printf untouched)"]
)
def test_backup_passes_root_as_one_argument_and_reports_only_success(invoke, root):
    args = [] if root is None else ["--asset-root", root]
    result, calls = invoke("backup-sqlite.sh", *args)
    assert result.returncode == 0, result.stderr
    assert len(calls) == 4 and calls[0] == PS
    assert [c[-1] for c in calls[1:3]] == [CID, CID]
    assert calls[3:] == [
        [
            "container",
            "exec",
            CID,
            "python",
            "-m",
            "src.storage.cli",
            "sqlite-backup",
            "--database",
            "/app/data/dayforge-v2.db",
            "--backup-dir",
            "/app/backups",
            "--asset-root",
            root or "/app/data/assets",
        ]
    ]
    assert "Backup created" in result.stdout


@pytest.mark.parametrize(
    "args",
    [
        ["--asset-root"],
        ["--asset-root", "/"],
        ["--asset-root", "relative"],
        ["--asset-root", ""],
        ["ignored"],
        ["--asset-root", "/valid", "extra"],
    ],
)
def test_backup_bad_arguments_do_not_launch_any_process(invoke, args):
    result, calls = invoke("backup-sqlite.sh", *args)
    assert result.returncode == 2 and not calls


def test_failed_backup_does_not_report_success(invoke):
    result, calls = invoke("backup-sqlite.sh", failure="sqlite-backup")
    assert result.returncode == 42 and len(calls) == 4
    assert "Backup created" not in result.stdout


@pytest.mark.parametrize(
    "options",
    [
        [],
        ["--cancel-active-timers"],
        ["--asset-root", "/app/data/icon space"],
        ["--cancel-active-timers", "--asset-root", "/app/data/assets"],
        ["--asset-root", "/app/data/assets", "--cancel-active-timers"],
    ],
)
def test_restore_verifies_epoch_and_leaves_backend_stopped(invoke, options):
    result, calls = invoke(
        "restore-sqlite.sh", BACKUP, "--expected-instance", INSTANCE, *options
    )
    assert result.returncode == 0, result.stderr
    assert [c for c in calls if "stop" in c] == [["container", "stop", CID]]
    assert [c for c in calls if "ps" in c] == [PS] * 3
    assert not any("up" in call for call in calls)
    runs = [c for c in calls if "run" in c]
    assert len(runs) == 3
    base = [
        *COMPOSE,
        "run",
        "--rm",
        "--no-deps",
        "backend",
        "python",
        "-m",
        "src.storage.cli",
    ]
    root = (
        options[options.index("--asset-root") + 1]
        if "--asset-root" in options
        else "/app/data/assets"
    )
    target = ["--database", "/app/data/dayforge-v2.db"]
    roots = ["--asset-root", root]
    assert runs[0] == base + [
        "sqlite-restore",
        "--backup-file",
        "/app/backups/" + BACKUP,
        *target,
        "--safety-backup-dir",
        "/app/backups",
        *roots,
        "--expected-instance",
        INSTANCE,
        *(["--cancel-active-timers"] if "--cancel-active-timers" in options else []),
    ]
    assert runs[1] == base + ["sqlite-verify", *target, *roots]
    assert runs[2] == base + [
        "sqlite-verify-startup",
        *target,
        *roots,
        "--expected-instance",
        INSTANCE,
        "--expected-epoch",
        EPOCH,
    ]
    assert (
        "Restore verified" in result.stdout
        and "DAYFORGE_EXPECTED_SYNC_EPOCH=" + EPOCH in result.stdout
    )


@pytest.mark.parametrize(
    "failure,count",
    [
        ("ps", 1),
        ("inspect", 2),
        ("stop", 6),
        ("sqlite-restore", 9),
        ("sqlite-verify", 10),
        ("sqlite-verify-startup", 11),
    ],
)
def test_restore_error_never_restarts_or_retries_unconditionally(
    invoke, failure, count
):
    result, calls = invoke(
        "restore-sqlite.sh", BACKUP, "--expected-instance", INSTANCE, failure=failure
    )
    assert result.returncode != 0 and len(calls) == count
    assert "Restore verified" not in result.stdout
    assert not any("up" in call for call in calls)
    if failure.startswith("sqlite-"):
        assert "no automatic restart/retry" in result.stderr


@pytest.mark.parametrize("epoch", ["", "invalid", EPOCH + "\nsync_epoch=" + EPOCH])
def test_restore_with_missing_or_ambiguous_receipt_stays_stopped(invoke, epoch):
    result, calls = invoke(
        "restore-sqlite.sh", BACKUP, "--expected-instance", INSTANCE, epoch=epoch
    )
    assert (
        result.returncode
        and len(calls) == 9
        and "Restore verified" not in result.stdout
    )


def test_restore_termination_preserves_stop_without_post_restore_actions(invoke):
    result, calls = invoke(
        "restore-sqlite.sh",
        BACKUP,
        "--expected-instance",
        INSTANCE,
        terminate="sqlite-restore",
    )
    assert result.returncode == 143
    assert len(calls) == 9 and not any(
        "up" in call or "sqlite-verify" in call for call in calls
    )
    assert "no automatic restart/retry" in result.stderr


@pytest.mark.parametrize(
    "args",
    [
        [],
        ["../" + BACKUP],
        ["/app/data/" + BACKUP],
        ["unknown.db"],
        [BACKUP],
        [BACKUP, "--expected-instance", "invalid"],
        [BACKUP, "--expected-instance", INSTANCE, "--expected-instance", INSTANCE],
        [BACKUP, "unknown"],
        [BACKUP, "--cancel-active-timers", "--cancel-active-timers"],
        [BACKUP, "--asset-root"],
        [BACKUP, "--asset-root", ""],
        [BACKUP, "--asset-root", "/"],
        [BACKUP, "--asset-root", "relative"],
        [BACKUP, "--asset-root", "/valid", "--asset-root", "/other"],
    ],
)
def test_invalid_restore_arguments_never_stop_the_service(invoke, args):
    result, calls = invoke("restore-sqlite.sh", *args)
    assert result.returncode == 2 and not calls


@pytest.mark.parametrize("script", ["backup-sqlite.sh", "restore-sqlite.sh"])
@pytest.mark.parametrize("project", [None, "other-authorized-deployment"])
def test_scope_uses_real_script_directory_even_from_another_project(
    invoke, script, project
):
    args = (
        []
        if script == "backup-sqlite.sh"
        else [BACKUP, "--expected-instance", INSTANCE]
    )
    result, calls = invoke(script, *args, project=project, symlink=True)
    assert result.returncode == 0, result.stderr
    assert all(
        call[: len(COMPOSE)] == COMPOSE for call in calls if call[0] == "compose"
    )


@pytest.mark.parametrize("ids", [CID[:12], CID + "\n" + OTHER_CID, "g" * 64])
def test_ambiguous_target_never_inspected_or_stopped(invoke, ids):
    result, calls = invoke(
        "restore-sqlite.sh", BACKUP, "--expected-instance", INSTANCE, ids=ids
    )
    assert result.returncode != 0 and calls == [PS]


@pytest.mark.parametrize(
    "binding,service,oneoff",
    [
        (("unrelated-sensitive-test-value",), "backend", "False"),
        ((), "backend", "False"),
        ((INSTANCE, INSTANCE), "backend", "False"),
        ((INSTANCE, EPOCH), "backend", "False"),
        ((INSTANCE,), "other-service", "False"),
        ((INSTANCE,), "backend", "True"),
    ],
)
def test_wrong_container_configuration_never_stops_or_discloses_it(
    invoke, binding, service, oneoff
):
    result, calls = invoke(
        "restore-sqlite.sh",
        BACKUP,
        "--expected-instance",
        INSTANCE,
        binding=binding,
        service=service,
        oneoff=oneoff,
    )
    assert result.returncode != 0 and len(calls) in (3, 4)
    assert calls[0] == PS and calls[1][:3] == ["container", "inspect", "--format"]
    assert not any("stop" in call or "run" in call for call in calls)
    assert "unrelated-sensitive-test-value" not in result.stdout + result.stderr


def test_new_restore_target_has_no_service_to_stop(invoke):
    result, calls = invoke(
        "restore-sqlite.sh", BACKUP, "--expected-instance", INSTANCE, ids=""
    )
    assert result.returncode == 0, result.stderr
    assert [c for c in calls if "ps" in c] == [PS] * 3
    runs = [c for c in calls if "run" in c]
    assert len(runs) == 3 and not any("stop" in c or "inspect" in c for c in calls)
    assert [c[: len(COMPOSE) + 1] for c in runs] == [[*COMPOSE, "run"]] * 3
    assert "--expected-instance" in runs[0] and INSTANCE in runs[0]


@pytest.mark.parametrize("state", ["exited", "created"])
def test_restore_validates_an_already_stopped_container_without_exec(invoke, state):
    result, calls = invoke(
        "restore-sqlite.sh", BACKUP, "--expected-instance", INSTANCE, states=[state]
    )
    assert result.returncode == 0, result.stderr
    assert not any("exec" in c or "stop" in c for c in calls)
    assert any("sqlite-restore" in c for c in calls)


@pytest.mark.parametrize("script", ["backup-sqlite.sh", "restore-sqlite.sh"])
@pytest.mark.parametrize(
    "mismatch",
    [
        {"directory": "/other/backend"},
        {"config_file": "/other/backend/docker-compose.yml"},
    ],
)
def test_same_project_service_and_instance_in_another_checkout_are_rejected(
    invoke, script, mismatch
):
    args = (
        []
        if script == "backup-sqlite.sh"
        else [BACKUP, "--expected-instance", INSTANCE]
    )
    result, calls = invoke(script, *args, binding=[INSTANCE], **mismatch)
    assert result.returncode != 0 and calls[0] == PS
    assert not any("stop" in c or "exec" in c or "run" in c for c in calls)


@pytest.mark.parametrize(
    "initial,next_id", [(CID, OTHER_CID), (CID, ""), ("", OTHER_CID)]
)
def test_container_replaced_after_initial_check_cannot_be_stopped_or_used(
    invoke, initial, next_id
):
    result, calls = invoke(
        "restore-sqlite.sh",
        BACKUP,
        "--expected-instance",
        INSTANCE,
        ids=initial,
        listings=[initial, next_id],
    )
    assert result.returncode != 0 and not any("run" in c for c in calls)
    assert [c for c in calls if "stop" in c] == (
        [["container", "stop", CID]] if initial else []
    )
    assert "Restore verified" not in result.stdout


@pytest.mark.parametrize(
    "states,restored",
    [
        (["running", "running"], False),
        (["running", "exited", "running"], True),
    ],
)
def test_service_restarting_inside_window_refuses_maintenance_or_success(
    invoke, states, restored
):
    result, calls = invoke(
        "restore-sqlite.sh", BACKUP, "--expected-instance", INSTANCE, states=states
    )
    assert (
        result.returncode != 0 and any("sqlite-restore" in c for c in calls) == restored
    )
    assert [c for c in calls if "stop" in c] == [["container", "stop", CID]]
    assert "Restore verified" not in result.stdout
