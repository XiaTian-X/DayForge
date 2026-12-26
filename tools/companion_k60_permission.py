"""Check the K60 testbed's package-scoped HyperOS permission before a fresh ordinary shard."""

import re
import time
import uuid

from tools.companion_full_recovery import RecoveryUnsafe
from tools.companion_full_shards import K60_POPUP_QUERY, _admitted, _installed, is_k60_serial
from tools.run_android_tests import TARGET
from tools.run_command_process_gates import Host, require, save

def package_mode(raw):
    if raw.strip() == "No operations.":
        return "default"
    match = re.fullmatch(r"(?:MIUIOP\(10021\)|10021):[ \t]*(allow|ignore|default)(?:;[^\r\n]*)?", raw.strip())
    return match[1] if match else None


def prepare_new_shard(gate, index, plan):
    require(is_k60_serial(gate.serial) and plan["serial"] == gate.serial, "K60 session device differs")
    require(index in (0, 1, 2), "Unexpected physical shard")
    hashes = plan["ordinary_apk_sha256"]
    _admitted(gate, hashes)
    name = f"shard-{index}-permission-{uuid.uuid4().hex}"
    prepare_popup(gate, name, gate.run / "ordinary-apks" / (TARGET + ".apk"), hashes,
                  plan["started_unix"] + plan["session_seconds"] - time.time(),
                  {"session_id": plan["session_id"], "index": index})


def prepare_popup(gate, name, path, hashes, seconds, scope):
    """After discovery, verify the original image and wait only for an owner-made choice."""
    require(is_k60_serial(gate.serial), "The permission applies only to the registered K60")
    directory = gate.run / name
    directory.mkdir()
    host = Host(gate.adb, gate.serial, directory, seconds)
    installed = gate.adb_command(name + "/packages", "shell", "pm", "list", "packages", "--user", "0", TARGET)
    listing = set(installed.read_text().strip().splitlines())
    require(all(line.startswith("package:") for line in listing), "Unexpected target package query result")
    if "package:" + TARGET not in listing:
        result = gate.adb_command(name + "/preinstall", "install", "--user", "0", str(path))
        require("Success" in result.read_text().splitlines(), "Preinstall did not confirm the testbed APK")
    def verify_image(when):
        try:
            return _installed(gate, name + "/" + when, hashes[:1], packages=(TARGET,), user=0)[TARGET]
        except (OSError, ValueError) as err:
            # An image that cannot be identified must not be uninstalled by the outer cleanup.
            raise RecoveryUnsafe(f"Cannot establish ownership of the installed testbed: {err}") from err
    before = verify_image("before")
    # Evidence files are unique per attempt. A resumed preparation reads live state again.
    context = {**scope, "run": gate.run.name,
               "package": TARGET, "user": 0, "operation": 10021, "installed": before}
    raw = host.text(*K60_POPUP_QUERY)
    (directory / "initial-appop.log").write_text(raw + "\n")
    # The installer can briefly report no recorded operation before vendor policy settles.
    if raw == "No operations.":
        host.pause(5)
        raw = host.text(*K60_POPUP_QUERY)
        (directory / "settled-appop.log").write_text(raw + "\n")
    mode = package_mode(raw)
    require(mode in ("allow", "ignore", "default"), f"Cannot establish package-scoped popup mode. Inspect {directory}")
    if mode in ("ignore", "default"):
        # Open only the standard system page. The device owner performs any permission change.
        settings = ("shell", "am", "start", "-W", "--user", "0", "-a", "android.settings.APPLICATION_DETAILS_SETTINGS",
                    "-d", "package:" + TARGET, "-p", "com.android.settings")
        opened = False
        try:
            output = gate.adb_command(name + "/settings", *settings, timeout=20).read_text()
            opened = "Status: ok" in output.splitlines()
        except (ValueError, OSError) as err:
            (directory / "settings-error.txt").write_text(type(err).__name__ + "\n")
        instructions = "请在 K60 的 DayForge 测试包「其他权限」中将「后台弹出界面」设为「始终允许」。"
        save(directory / "owner-action-required.json", {**context, "initial_mode": mode, "settings_opened": opened, "instructions": instructions})
        print(f"{instructions} {directory}", flush=True)
        while mode in ("ignore", "default"):
            host.pause(5)
            raw = host.text(*K60_POPUP_QUERY)
            mode = package_mode(raw)
        if mode != "allow":
            (directory / "unresolved-appop.log").write_text(raw + "\n")
            raise ValueError(f"Package-scoped popup permission became indeterminate. Inspect {directory}")
    if verify_image("ready") != before:
        raise RecoveryUnsafe("Target changed during permission preparation")
    final = host.text(*K60_POPUP_QUERY)
    (directory / "final-appop.log").write_text(final + "\n")
    require(package_mode(final) == "allow", f"Package-scoped permission changed before shard preparation: {directory}")
    save(directory / "ready.json", {**context, "mode": "allow"})
