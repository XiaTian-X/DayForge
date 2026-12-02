"""Host-only checks for the dedicated Mi 6 instrument protocol."""
import copy
import hashlib
import json
import struct
import tempfile
import unittest
import zlib
from pathlib import Path
from types import SimpleNamespace
from uuid import uuid4

from tools import run_companion_switch_restart as runner
from tools.run_command_process_gates import Failed


class SwitchRestartProtocolTest(unittest.TestCase):
    def test_component_must_target_only_the_isolated_app(self):
        block = (
            '  E: instrumentation (line=17)\n'
            '    A: android:name(0x01010003)="com.dayforge.CompanionSwitchRestartDriver"\n'
            '    A: android:targetPackage(0x01010021)="com.dayforge.testbed"\n'
            '    A: android:targetProcesses(0x01010541)="com.dayforge.testbed"\n'
        )
        runner.declared_driver(block)
        for invalid in (block + block, block.replace("com.dayforge.testbed", "com.dayforge"),
                        block.replace("CompanionSwitchRestartDriver", "CountCommandProcessDriver")):
            with self.subTest(invalid=invalid), self.assertRaises(Failed):
                runner.declared_driver(invalid)

    def test_native_phase_requires_its_nonce_pid_and_single_success_terminal(self):
        nonce = str(uuid4())
        phase = runner.PHASES[0]
        result = {"run": nonce, "phase": phase, "pid": 112}
        field = "INSTRUMENTATION_RESULT: df_companion_off=" + json.dumps(result) + "\n"
        end = "INSTRUMENTATION_CODE: -1\n"
        self.assertEqual(result, runner.parse_phase(field + end, nonce, phase))
        for invalid in (field + "INSTRUMENTATION_CODE: 0", end, field + field + end,
                        field + end + end, field.replace(nonce, str(uuid4())) + end,
                        field.replace(phase, runner.PHASES[2]) + end,
                        field.replace('"pid": 112', '"pid": true') + end):
            with self.subTest(invalid=invalid), self.assertRaises(Failed):
                runner.parse_phase(invalid, nonce, phase)

    def test_original_private_json_and_control_pngs_must_match_the_native_result(self):
        def chunk(name, value):
            crc = zlib.crc32(name + value) & 0xffffffff
            return struct.pack(">I", len(value)) + name + value + struct.pack(">I", crc)

        png = (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", 1, 1, 8, 0, 0, 0, 0))
               + chunk(b"IDAT", zlib.compress(b"\0\0")) + chunk(b"IEND", b""))
        run, phase = str(uuid4()), runner.PHASES[0]
        info = {"run": run, "phase": phase, "pid": 9, "ui": {
            name: {"file": name + ".png", "window": 16, "width": 1, "height": 1,
                   "sha256": hashlib.sha256(png).hexdigest()} for name in runner.UI_CAPTURES[0]}}
        raw_json = json.dumps(info, separators=(",", ":"))
        result = "INSTRUMENTATION_RESULT: df_companion_off=" + raw_json + "\nINSTRUMENTATION_CODE: -1\n"
        files = {phase + ".json": raw_json.encode(), **{n + ".png": png for n in info["ui"]}}
        prefix = "no_backup/companion-switch-restart/" + run + "/"

        def call(*args):
            self.assertEqual(("exec-out", "run-as", runner.TARGET, "cat"), args[:-1])
            self.assertTrue(args[-1].startswith(prefix))
            return SimpleNamespace(stdout=files[args[-1][len(prefix):]])

        host = SimpleNamespace(call=call)
        with tempfile.TemporaryDirectory() as folder:
            saved = runner.original_receipt(host, Path(folder), result, run, phase, info)
            self.assertEqual(hashlib.sha256(raw_json.encode()).hexdigest(), saved["receipt_sha256"])
        files["A-device-off.png"] = b"bad"
        with tempfile.TemporaryDirectory() as folder, self.assertRaises(Failed):
            runner.original_receipt(host, Path(folder), result, run, phase, info)
        files[phase + ".json"] = (raw_json + "\n").encode()
        with tempfile.TemporaryDirectory() as folder, self.assertRaises(Failed):
            runner.original_receipt(host, Path(folder), result, run, phase, info)

    def test_cold_restart_chain_keeps_device_choice_and_first_account_off_independent(self):
        run = str(uuid4())
        records = []
        for i, phase in enumerate(runner.PHASES):
            result = {"run": run, "phase": phase, "pid": i + 2, "prior_pids": list(range(2, i + 2)),
                      "previous_sha256": str(i - 1) * 64 if i else None}
            records.append({"result": result, "receipt_sha256": str(i) * 64})

        a, b, c = [item["result"] for item in records]
        a.update(account=runner.role_id(run, "A"), auth_generation=str(uuid4()),
                 server_epoch_absent=True, device_transitions=[False, True, False])
        b.update(a_auth_generation=a["auth_generation"], a_reopened_off=True, b_auth_generation=str(uuid4()),
                 b_before=runner.account_state(run, "B", False), b_after=runner.account_state(run, "B", True),
                 b_disable_touches=1)
        c.update(b_auth_generation=b["b_auth_generation"], b_reopened=runner.account_state(run, "B", True),
                 c_state=runner.account_state(run, "C", False))
        for account, result in (("A", b), ("B", c), ("C", c)):
            result[account.lower() + "_count"] = {
                "habit": runner.role_id(run, "count-" + account), "fact": str(uuid4()), "outbox": str(uuid4()),
                "outcome": "SAVED_ADD", "saved_panda": account == "C", "home_samples": 3,
                "unified_present_in_samples": False, "fact_count": 1, "completion_outbox_count": 1, "original_touches": 1,
            }
        runner.validate_chain(records)
        for field, change in (
            ("repeated pid", lambda v: v[2]["result"].update(pid=3)),
            ("foreign predecessor", lambda v: v[1]["result"].update(previous_sha256="a" * 64)),
            ("other login", lambda v: v[1]["result"].update(a_auth_generation=str(uuid4()))),
            ("wrong persisted owner", lambda v: v[2]["result"]["b_reopened"].update(owner=c["c_state"]["owner"])),
            ("selection generation", lambda v: v[2]["result"]["b_reopened"].update(selection_generation=None)),
            ("device flag", lambda v: v[2]["result"]["b_reopened"].update(device_key=False)),
            ("early panda", lambda v: v[1]["result"]["a_count"].update(saved_panda=True)),
            ("missing positive control", lambda v: v[2]["result"]["c_count"].update(saved_panda=False)),
            ("second outbox", lambda v: v[2]["result"]["b_count"].update(completion_outbox_count=2)),
        ):
            broken = copy.deepcopy(records)
            change(broken)
            with self.subTest(field=field), self.assertRaises(Failed):
                runner.validate_chain(broken)


if __name__ == "__main__":
    unittest.main()
