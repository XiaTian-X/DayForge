"""Actual host/uv/Uvicorn shutdown, not Android or USB behavior evidence."""

import asyncio
import json
import os
from pathlib import Path
import secrets
import signal
import ssl
import time

import pytest
from urllib.error import URLError
from urllib.request import urlopen
from uuid import uuid4

from scripts.sync_acceptance_fixture import AcceptanceClient, Replica
from src.config import Settings
from tests.account_fixtures import TEST_ACCOUNT_PASSWORD
from tests.android_replica_recovery_server import USERNAME
from tests.owned_android_host import start_owned_host
from tests.test_next_structural_sync import metric, operation
from tests.test_android_replica_recovery_server import write_new_metric


@pytest.mark.parametrize("stop_signal", [signal.SIGTERM, signal.SIGINT])
@pytest.mark.parametrize(
    "host", ["android_joint_server", "android_replica_recovery_server"]
)
def test_owned_joint_host_stops_with_terminal_proof_even_with_repeated_signals(
    tmp_path, stop_signal, host, joint_tls_directory
):
    backend = Path(__file__).resolve().parents[1]
    names = {name.casefold() for name in Settings.model_fields}
    environment = {
        name: value
        for name, value in os.environ.items()
        if name.casefold() not in names
        and name.upper() != "UV_ENV_FILE"
        and not name.upper().startswith("UVICORN_")
        and name.casefold() != "web_concurrency"
    }
    environment.update(
        PYTHONPATH=str(backend),
        ENVIRONMENT="development",
        JWT_SECRET_KEY=secrets.token_urlsafe(48),
        UV_PROJECT_ENVIRONMENT=str(backend / ".venv"),
    )
    directory = tmp_path / "joint-backend"
    with (tmp_path / "process.log").open("x") as output:
        deadline = time.monotonic() + 45
        process = start_owned_host(
            backend,
            [
                "-c",
                "import os, runpy; from pathlib import Path; "
                "Path('owner.pid').write_text(str(os.getpid())); "
                f"runpy.run_module('tests.{host}', run_name='__main__'); "
                # A late signal after serve() returns must still allow normal exit.
                f"os.kill(os.getpid(), {int(stop_signal)})",
                "--tls-directory",
                str(joint_tls_directory),
                "--directory",
                str(directory),
            ],
            cwd=tmp_path,
            env=environment,
            log=output,
            timeout=45,
        )
        try:
            while not (directory / "ready.json").exists():
                assert process.poll() is None
                assert time.monotonic() < deadline
                time.sleep(0.05)
            ready = json.loads((directory / "ready.json").read_text())
            recovery = host == "android_replica_recovery_server"
            url = ready["restored_url" if recovery else "url"]
            assert url.startswith("https://127.0.0.1:")
            tls = ssl.create_default_context(cafile=joint_tls_directory / "ca.pem")
            with pytest.raises(URLError) as untrusted:
                urlopen(
                    url + "/health",
                    timeout=5,
                    context=ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT),
                )
            assert isinstance(untrusted.value.reason, ssl.SSLCertVerificationError)
            with urlopen(
                url + "/api/v2/system/identity", timeout=5, context=tls
            ) as response:
                assert response.status == 200
                identity = json.load(response)
                assert identity["protocol_version"] == 5
                assert "dayforge_first_release_v1" in identity["capabilities"]
                assert identity["server_instance_id"] == ready["server_instance_id"]
                assert (
                    identity["sync_epoch"]
                    == ready["restored_epoch" if recovery else "sync_epoch"]
                )
            client = AcceptanceClient(url, ssl_context=tls)
            logged_in = client.login(
                USERNAME if recovery else "joint-core", TEST_ACCOUNT_PASSWORD
            )
            me = client.request(
                "GET",
                "/api/v2/me",
                token=logged_in["access_token"],
            )
            assert me["public_id"] == logged_in["user_id"]
            if not recovery:
                # A separate synthetic account owns the complete COUNT command journey.
                # The extra seeded identity never borrows joint-core's private data.
                count_login = client.login("joint-count-command", TEST_ACCOUNT_PASSWORD)
                count_me = client.request(
                    "GET", "/api/v2/me", token=count_login["access_token"]
                )
                assert count_me["public_id"] == count_login["user_id"]
                assert count_me["public_id"] != me["public_id"]
                coalesced_login = client.login(
                    "joint-scheduler-coalesced", TEST_ACCOUNT_PASSWORD
                )
                coalesced_me = client.request(
                    "GET",
                    "/api/v2/me",
                    token=coalesced_login["access_token"],
                )
                assert coalesced_me["public_id"] == coalesced_login["user_id"]
                assert coalesced_me["public_id"] not in {
                    me["public_id"],
                    count_me["public_id"],
                }
                client.replica = Replica(
                    ready["server_instance_id"], ready["sync_epoch"]
                )
                config_ids = set()
                receipts = {}
                shared_metric_uuid = str(uuid4())
                for username in ("joint-config", "joint-config-phases"):
                    login = client.login(username, TEST_ACCOUNT_PASSWORD)
                    config_me = client.request(
                        "GET", "/api/v2/me", token=login["access_token"]
                    )
                    assert config_me["public_id"] == login["user_id"]
                    config_ids.add(config_me["public_id"])
                    token = login["access_token"]
                    device = client.register_device(token, str(uuid4()))
                    item = operation(
                        metric(),
                        identity=shared_metric_uuid,
                        kind="metric",
                        revision=None,
                    )
                    accepted = client.push(token, device, [item], set())["results"]
                    assert len(accepted) == 1 and accepted[0]["status"] == "applied"
                    receipts[username] = {
                        key: accepted[0][key]
                        for key in (
                            "operation_id",
                            "entity_type",
                            "entity_uuid",
                            "status",
                        )
                    } | {"action": "upsert"}
                assert len(config_ids) == 2
                assert config_ids.isdisjoint(
                    {me["public_id"], count_me["public_id"], coalesced_me["public_id"]}
                )
            if recovery:
                asyncio.run(write_new_metric(ready, tls))
            assert int((tmp_path / "owner.pid").read_text()) == process.pid
            # Exercise both group delivery and a repeated direct signal.
            os.killpg(process.pid, stop_signal)
            if process.poll() is None:
                process.send_signal(stop_signal)
            assert process.wait(timeout=15) == 0
            proof = json.loads((directory / "complete.json").read_text())
            if recovery:
                assert proof["backup_stopped"] is True
                assert proof["old_jwt_rejected"] and proof["wrong_owner_denied"]
                for name in ("source", "restored"):
                    assert proof[name]["valid"] is True
                    assert proof[name]["active_timer_count"] == 0
                    assert proof[name]["protocol_version"] == 5
                    assert proof[name]["sync_epoch"] == ready[name + "_epoch"]
                assert proof["source"]["post_recovery_metric_count"] == 0
                assert proof["restored"]["post_recovery_metric_count"] == 1
            else:
                assert proof["valid"] is True
                assert proof["active_timer_count"] == 0
                assert proof["protocol_version"] == 5
                assert proof["server_instance_id"] == ready["server_instance_id"]
                assert proof["sync_epoch"] == ready["sync_epoch"]
                assert proof["row_counts"]["users"] == 12
                assert receipts["joint-config"] != receipts["joint-config-phases"]
                assert proof["config_phase_receipts"] == [
                    receipts["joint-config-phases"]
                ]
        finally:
            if process.poll() is None:
                os.killpg(process.pid, signal.SIGKILL)
                process.wait(timeout=10)
