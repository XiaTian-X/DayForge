"""Rejection tests for journal admission, production checkpoints and the recovered terminal."""
import copy
import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import uuid

from tools import companion_journal_admission as admission
from tools import run_companion_journal_restart as journal
from tools.run_command_process_gates import Failed, TARGET


def raw(value):
    return json.dumps(value, separators=(",", ":")).encode()


class JournalGateTest(unittest.TestCase):
    def setUp(self):
        self.run = str(uuid.uuid4())
        self.nonce = str(uuid.uuid4())
        a, b = str(uuid.uuid4()), str(uuid.uuid4())
        self.steps = []
        # A starts confirmed. Only the second stage may leave a preference behind.
        for index, phase in enumerate(("confirm", "wear", "correct", "restore")):
            previous = self.steps[-1] if index else None
            before = copy.deepcopy(previous["after"]) if index else None
            if before:
                before["album"] = [None, [True], [True, True], [False, False]][index]
            after = {"selection": "d" * 64, "facts": str(index) * 64, "queue": str(index + 4) * 64,
                     "wear": "d" * 64 if index == 1 else None,
                     "actor": "PANDA" if index in (1, 3) else None,
                     "mode": "FULL" if index in (1, 3) else "OFF",
                     "days": int(not index), "round": int(bool(index)),
                     "album": [None, None, [False, False], [True, False]][index]}
            self.steps.append({"phase": phase, "pid": 90 + index, "run": self.run, "nonce": self.nonce,
                               "previous_sha256": hashlib.sha256(raw(previous)).hexdigest() if previous else None,
                               "prior_pids": list(range(90, 90 + index)), "before": before, "after": after,
                               "identity": "f" * 64, "a": a, "b": b if index else None,
                               "extra_retained": True if index == 2 else None,
                               "leaf_retained": True if index == 2 else None,
                               "manual_rewear": True if index == 3 else None})

    def check_steps(self):
        history = []
        for i, body in enumerate(self.steps):
            history.append(journal.validate_step(raw(body), self.run, self.nonce, 90 + i, history))
        return history

    def reject(self, index, **changes):
        # Stop right at the altered step. A later hash mismatch must not hide a permissive check.
        original = self.steps
        try:
            self.steps = copy.deepcopy(original[:index + 1])
            self.steps[-1].update(changes)
            with self.assertRaises(Failed):
                self.check_steps()
        finally:
            self.steps = original

    def test_four_cold_witnesses_are_accepted(self):
        self.assertEqual(4, len(self.check_steps()))

    def test_stale_process_and_cross_account_receipts_fail(self):
        for k, bad in (("pid", 90), ("nonce", self.run), ("run", self.nonce), ("identity", "a" * 64),
                       ("a", self.steps[2]["b"]), ("b", self.nonce), ("prior_pids", [91, 90]),
                       ("phase", "restore"), ("previous_sha256", "f" * 64)):
            self.reject(2, **{k: bad})

    def test_same_counts_do_not_excuse_drift_in_facts_outbox_or_leaf(self):
        for key in ("queue", "facts", "wear", "selection"):
            self.reject(2, before=dict(self.steps[2]["before"], **{key: "a" * 64}))
        self.reject(1, before=dict(self.steps[1]["before"], album=[]))
        self.reject(1, after=dict(self.steps[1]["after"], round=0))
        self.reject(2, before=dict(self.steps[2]["before"], actor="CAT"))

    def test_undo_revalidation_and_manual_dressing_are_required(self):
        self.reject(2, extra_retained=False)
        self.reject(2, leaf_retained=False)
        self.reject(2, after=dict(self.steps[2]["after"], album=[False, True]))
        self.reject(3, manual_rewear=False)
        self.reject(3, after=dict(self.steps[3]["after"], wear="d" * 64))
        self.reject(3, after=dict(self.steps[3]["after"], album=[1, 0]))

    def test_private_receipt_must_match_the_only_normal_terminal(self):
        receipt = raw(self.steps[-1])
        log = "INSTRUMENTATION_RESULT: df_journal=" + receipt.decode() + "\nINSTRUMENTATION_CODE: -1\n"
        journal.terminal(log, receipt)
        for bad in (log + log, log + "INSTRUMENTATION_ABORTED", log.replace("-1\n", "0\n"),
                    log + "INSTRUMENTATION_RESULT: df_journal_error=Error\n"):
            with self.assertRaises(Failed):
                journal.terminal(bad, receipt)
        with self.assertRaises(Failed):
            journal.terminal(log, raw(self.steps[1]))

    def test_early_driver_exit_cannot_pass_as_a_kill(self):
        aborted = "INSTRUMENTATION_RESULT: shortMsg=Process crashed.\nINSTRUMENTATION_CODE: 0\n"
        journal.interruption(aborted, True)
        for bad, sent in (("adb: device offline", True), ("", True), (aborted, False), ("INSTRUMENTATION_CODE: -1\n", True),
                          ("INSTRUMENTATION_RESULT: df_journal_error=timeout\n" + aborted, True)):
            with self.assertRaises(Failed):
                journal.interruption(bad, sent)

    def test_stale_checkpoint_and_timeout_sentinel_fail(self):
        host = journal.JournalHost("never-executed", "isolated", Path("."), 1)
        prior = self.check_steps()[:1]
        for left, stamp in ((None, b"stale"), (b"", raw(self.steps[0]))):
            with patch.object(host, "read", side_effect=[stamp, left]), self.assertRaises(Failed):
                host.verify_history(self.run, prior)

    def test_permission_preparation_cannot_change_discovery_or_select_individual_tests(self):
        with tempfile.TemporaryDirectory() as tmp:
            gate = admission.JournalGate(Path(tmp))
            gate.serial = "synthetic"
            target = Path(tmp) / "testbed.apk"
            target.write_bytes(b"synthetic-apk")
            args = (tuple(sorted(admission.CLASSES)), admission.REQUIRED, [target],
                    [admission.digest(target)], Path(tmp) / "discovery.log")
            with patch.object(admission, "is_k60_serial", return_value=True), \
                    patch.object(admission, "prepare_popup") as prepare, \
                    patch.object(admission.Gate, "run_targeted") as original:
                with self.assertRaises(Failed):
                    gate.run_targeted(args[0], set(), *args[2:])
                prepare.assert_not_called()
                original.assert_not_called()
                gate.run_targeted(*args)
                prepare.assert_called_once_with(gate, "journal-permission", target, args[3], 1800, {"scope": "journal"})
                original.assert_called_once_with(*args)
                target.write_bytes(b"drift")
                with self.assertRaises(Failed):
                    gate.run_targeted(*args)
                self.assertEqual(1, original.call_count)

    def test_instrument_must_match_testbed_and_main_process(self):
        section = ('E: instrumentation\n  A: android:name(1)="{}"\n  A: android:targetPackage(2)="' +
                   TARGET + '"\n  A: android:targetProcesses(3)="' + TARGET + '"\n')
        driver = section.format(admission.DRIVER)
        manifest = section.format("com.dayforge.HiltTestRunner") + driver
        admission.verify_manifest(manifest)
        for text in (driver, manifest + driver, manifest.replace(TARGET, "wrong")):
            with self.assertRaises(Failed):
                admission.verify_manifest(text)

    def test_pin_and_recomputed_admission_are_both_required(self):
        with tempfile.TemporaryDirectory() as tmp:
            run = Path(tmp)
            file = run / "journal-admission.json"
            fixed = {"format": admission.JOURNAL, "serial": "fixed"}
            file.write_bytes(raw(fixed))
            pin = hashlib.sha256(file.read_bytes()).hexdigest()
            with patch.object(admission, "candidate", return_value=fixed):
                admission.admit(run, pin, "fixed")
                with self.assertRaises(Failed):
                    admission.admit(run, "f" * 64, "fixed")
            with patch.object(admission, "candidate", return_value={"serial": "wrong"}), self.assertRaises(Failed):
                admission.admit(run, pin, "fixed")

    def test_permission_wait_cannot_consume_the_remaining_journey_on_timeout(self):
        from unittest.mock import Mock
        gate, status = Mock(), {}
        host = journal.PressureHost("never-executed", "isolated", Path("."), 1800)
        initial = host.deadline
        pair = {p: ["a" * 64] for p in admission.PACKAGES}
        for error in (TimeoutError, KeyboardInterrupt, journal.RecoveryUnsafe):
            host.deadline = initial
            gate.owned_device = True
            with self.subTest(error=error), patch.object(journal, "prepare_popup", side_effect=error("owner wait")), \
                    patch.object(journal.time, "monotonic", side_effect=[100, 1900]), self.assertRaises(error):
                journal.prepare_permission(gate, host, Path("."), pair, "pressure-add", status)
            self.assertEqual(1800, status["permission_seconds"])
            self.assertEqual(initial + 1800, host.deadline)
            self.assertEqual(gate.owned_device, error is not journal.RecoveryUnsafe)

    def test_cleanup_after_expiry_still_rejects_same_apk_at_another_path(self):
        host = journal.PressureHost("never-executed", "isolated", Path("."), 1)
        host.deadline = host.stage_deadline = 0
        pair = {p: ["a" * 64] for p in admission.PACKAGES}
        host.first_install = {p: [{"path": p + "/one/base.apk", "sha256": "a" * 64}] for p in pair}
        samples = []
        def observe():
            samples.append(host.remaining())
            if len(samples) == 1:
                return host.first_install
            return {p: [{"path": p + "/two/base.apk", "sha256": "a" * 64}] for p in pair}
        with tempfile.TemporaryDirectory() as tmp, patch.object(host, "installed_image", side_effect=observe):
            journal.verify_cleanup_image(host, Path(tmp), pair)
            self.assertEqual((0, 0), (host.deadline, host.stage_deadline))
            with self.assertRaises(journal.RecoveryUnsafe):
                journal.verify_cleanup_image(host, Path(tmp), pair)
        self.assertEqual(len(samples), 2)
        self.assertTrue(all(sample > 0 for sample in samples))
        self.assertEqual((0, 0), (host.deadline, host.stage_deadline))

    def test_replacement_with_the_same_apk_still_loses_ownership(self):
        host = journal.ContinuityHost("never-executed", "isolated", Path("."), 1)
        pair = {package: ["a" * 64] for package in admission.PACKAGES}
        def install(folder):
            return {p: [{"path": f"{folder}/{p}/base.apk", "sha256": "a" * 64}] for p in pair}
        with tempfile.TemporaryDirectory() as tmp, patch.object(host, "installed_image",
                side_effect=[install("one"), install("one"), install("two")]):
            host.image(Path(tmp), "first", pair)
            host.image(Path(tmp), "second", pair)
            with self.assertRaises(journal.RecoveryUnsafe):
                host.image(Path(tmp), "third", pair)

    def test_cancelled_second_install_cannot_clean_up_an_unrecognized_first_or_second_package(self):
        from unittest.mock import Mock
        gate = Mock()
        image = {"path": "/data/app/one/base.apk", "sha256": "a" * 64}
        package = admission.PACKAGES[0]
        installed = {package: image}
        def listings(*packages):
            return [Mock(read_text=Mock(return_value="package:" + p if p in packages else ""))
                    for p in admission.PACKAGES]
        with patch.object(journal, "_installed", return_value=installed) as verify:
            gate.adb_command.side_effect = listings(package)
            journal.check_partial_install(gate, installed)
            gate.adb_command.side_effect = listings(*admission.PACKAGES)
            with self.assertRaises(journal.RecoveryUnsafe):
                journal.check_partial_install(gate, installed)
            gate.adb_command.side_effect = listings(package)
            verify.return_value = {package: dict(image, path="/data/app/two/base.apk")}
            with self.assertRaises(journal.RecoveryUnsafe):
                journal.check_partial_install(gate, installed)

    def test_pid_transport_failure_cannot_mean_clean_shutdown(self):
        host = journal.JournalHost("never-executed", "isolated", Path("."), 1)
        with patch.object(host, "call") as call:
            call.return_value.returncode = 1
            call.return_value.stdout = b""
            call.return_value.stderr = b"error: device offline"
            with self.assertRaises(Failed):
                host.pids()
            call.return_value.stderr = b""
            self.assertEqual(set(), host.pids())

    def test_p4_gate_retains_previous_classes_and_rejects_one_missing_order(self):
        self.assertEqual(29, len(set(admission.P4_CLASSES)))
        self.assertLess(set(admission.CLASSES), set(admission.P4_CLASSES))
        self.assertLess(admission.REQUIRED, admission.P4_REQUIRED)
        with tempfile.TemporaryDirectory() as tmp, patch.object(admission, "is_k60_serial", return_value=False), \
                patch.object(admission.Gate, "run_targeted") as original:
            gate = admission.ContinuityGate(Path(tmp))
            gate.serial = "synthetic"
            gate.first_hashes = ["one", "two"]
            args = ([], ["one", "two"], Path(tmp) / "discovery.log")
            selected = tuple(sorted(admission.SECOND_CLASSES))
            self.assertEqual(admission.P4_REQUIRED, admission.FirstGate.required | gate.required)
            self.assertLessEqual(admission.REQUIRED, admission.FirstGate.required)
            missing = {("com.dayforge.ui.CheckCompanionFirstReadPhysicalTest", "homeCountCheckBAB")}
            with self.assertRaises(Failed):
                gate.run_targeted(selected, gate.required - missing, *args)
            with self.assertRaises(Failed):
                gate.run_targeted(selected, gate.required, [], ["one", "changed-test"], args[-1])
            with self.assertRaises(Failed):
                gate.run_targeted(tuple(sorted(admission.CLASSES)), admission.P4_REQUIRED, *args)
            original.assert_not_called()
            gate.run_targeted(selected, gate.required, *args)
            original.assert_called_once_with(selected, gate.required, *args)

    def test_second_apk_pair_must_match_before_installation(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            paths = [root / name for name in ("first.apk", "second.apk")]
            for path in paths:
                path.write_bytes(path.name.encode())
            gate = admission.ContinuityGate(root)
            gate.first_hashes = [admission.digest(path) for path in paths]
            with patch.object(admission.Gate, "apks", return_value=paths):
                self.assertEqual(paths, gate.apks())
                paths[1].write_bytes(b"new")
                with self.assertRaises(Failed):
                    gate.apks()

    def test_p4_part_cannot_authorize_any_journey(self):
        self.assertNotIn(admission.FIRST, admission.PROFILES)
        for group in journal.HOSTS:
            with self.assertRaises(Failed):
                journal.selected_host({"format": admission.FIRST}, group)
        plan = admission.split_plan("1" * 32, "2" * 64)
        self.assertEqual([27, 2], [len(plan[k]) for k in ("first", "second")])
        self.assertFalse(set(plan["first"]) & set(plan["second"]))
        self.assertEqual(set(admission.P4_CLASSES), set(plan["first"] + plan["second"]))
        with patch.object(admission, "SECOND_CLASSES", tuple(plan["first"][:2])), self.assertRaises(Failed):
            admission.split_plan("1" * 32, "2" * 64)

    def test_p4_second_part_seals_first_plan_proofs_and_exact_binaries(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(admission, "sources") as sources, \
                patch.object(admission, "inspect") as inspect, patch.object(admission, "check_ordinary") as ordinary:
            first, second = (Path(tmp).resolve() / (k * 32) for k in ("a", "b"))
            files = {"android/app/src/androidTest/java/" + c.replace(".", "/") + ".kt": "f" * 64
                     for c in admission.P4_DRIVERS.values()}
            sources.return_value = files
            ordinary.return_value = {"xml": "intact", "permission": "original", "cleanup": "absent"}
            inspect.return_value = {"sha256": "c" * 64, "signer": "same"}
            for run in (first, second):
                run.mkdir()
                snapshot = run / "sources.json"
                snapshot.write_bytes(raw({"serial": "fixed", "files": files}))
                admission.save(run / "p4-plan.json", admission.split_plan(first.name, admission.digest(snapshot)))
            original = admission.candidate(first, "fixed", admission.FIRST)
            admission.save(first / "p4-part.json", original)
            admission.save(second / "p4-start.json", admission.part_link(first, second.name))
            record = admission.candidate(second, "fixed", admission.CONTINUITY)
            self.assertEqual(record["first"], original)
            with self.assertRaises(Failed):
                admission.candidate(second, "other", admission.CONTINUITY)
            for key in ("xml", "permission", "cleanup"):
                ordinary.return_value = dict(original["ordinary"], **{key: "changed"})
                with self.assertRaises(Failed):
                    admission.candidate(second, "fixed", admission.CONTINUITY)
            ordinary.return_value = original["ordinary"]
            inspect.side_effect = lambda path, *args: {
                "sha256": "d" * 64 if second in path.parents else "c" * 64, "signer": "same"}
            with self.assertRaises(Failed):
                admission.candidate(second, "fixed", admission.CONTINUITY)
            inspect.side_effect = None
            (second / "p4-start.json").write_bytes(raw(admission.part_link(first, first.name)))
            with self.assertRaises(Failed):
                admission.candidate(second, "fixed", admission.CONTINUITY)

    def test_p4_drivers_require_both_manifest_entries_and_their_own_admission(self):
        section = ('E: instrumentation\n  A: android:name(1)="{}"\n  A: android:targetPackage(2)="' +
                   TARGET + '"\n  A: android:targetProcesses(3)="' + TARGET + '"\n')
        manifest = section.format("com.dayforge.HiltTestRunner") + "".join(
            section.format(item) for item in admission.P4_DRIVERS.values())
        admission.verify_manifest(manifest, True)
        old = {"format": "p3-journal-restart/v1"}
        self.assertIs(journal.JournalHost, journal.selected_host(old, "journal"))
        for group in ("continuity", "reading"):
            driver = admission.P4_DRIVERS[group]
            with self.assertRaises(Failed):
                admission.verify_manifest(manifest.replace(section.format(driver), ""), True)
            with self.assertRaises(Failed):
                journal.selected_host(old, group)
            new = {"format": admission.CONTINUITY, "groups": {group: list(journal.HOSTS[group].phases)}}
            self.assertIs(journal.HOSTS[group], journal.selected_host(new, group))
            new["groups"][group].pop()
            with self.assertRaises(Failed):
                journal.selected_host(new, group)

    def test_single_process_rehearsal_is_not_a_restart_or_formal_reading_admission(self):
        self.assertEqual(20, len(set(admission.READING_CLASSES)))
        self.assertEqual(admission.CLASSES + admission.READING_CLASSES, admission.P4_CLASSES)
        self.assertLessEqual(admission.REQUIRED | admission.READING_REQUIRED, admission.P4_REQUIRED)
        trial = {"format": admission.READING, "groups": {"rehearsal": ["reading"]}}
        self.assertIs(journal.ReadingHost, journal.selected_host(trial, "rehearsal"))
        self.assertEqual(("reading",), journal.ReadingHost.phases)
        for group in ("journal", "continuity", "reading"):
            trial["groups"][group] = list(journal.HOSTS[group].phases)
            with self.assertRaises(Failed):
                journal.selected_host(trial, group)
        for profile in ("unknown", admission.JOURNAL, admission.CONTINUITY):
            with self.assertRaises(Failed):
                journal.selected_host(dict(trial, format=profile), "rehearsal")

    def test_reading_gate_requires_all_twenty_classes_and_real_countdown(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(admission, "is_k60_serial", return_value=False), \
                patch.object(admission.Gate, "run_targeted") as original:
            gate = admission.ReadingGate(Path(tmp))
            gate.serial = "synthetic"
            args = ([], [], Path(tmp) / "discovery.log")
            classes = tuple(sorted(admission.READING_CLASSES))
            countdown = {("com.dayforge.ui.CompanionNavigationJourneyTest",
                          "originalCountdownControlsPauseResumeAndExpireOnceInTheSameSession")}
            with self.assertRaises(Failed):
                gate.run_targeted(classes, admission.READING_REQUIRED - countdown, *args)
            with self.assertRaises(Failed):
                gate.run_targeted(classes[1:], admission.READING_REQUIRED, *args)
            original.assert_not_called()
            gate.run_targeted(classes, admission.READING_REQUIRED, *args)
            original.assert_called_once_with(classes, admission.READING_REQUIRED, *args)

    def test_reading_history_is_bound_to_its_own_file_and_only_one_terminal(self):
        host = journal.ReadingHost("never-executed", "isolated", Path("."), 1)
        receipt = raw({"pid": 42})
        record = (json.loads(receipt), hashlib.sha256(receipt).hexdigest())
        with patch.object(host, "read", side_effect=[receipt, None]) as read:
            host.verify_history(self.run, [record])
            self.assertEqual((self.run, "reading", "json"), read.call_args_list[0].args)
        with patch.object(host, "read", return_value=b"{}"), self.assertRaises(Failed):
            host.verify_history(self.run, [record])
        log = "INSTRUMENTATION_RESULT: df_long_reading=" + receipt.decode() + "\nINSTRUMENTATION_CODE: -1\n"
        journal.terminal(log, receipt, host.bundle_key)
        with self.assertRaises(Failed):
            journal.terminal(log + "INSTRUMENTATION_RESULT: df_continuity=unexpected\n", receipt, host.bundle_key)
        with self.assertRaises(Failed):
            journal.interruption(log, True)

    def test_reading_wall_clock_includes_pause_and_frames_match_private_manifest(self):
        image = b"\x89PNG\r\n\x1a\n" + bytes(4) + b"IHDR" + bytes(24) + b"IEND" + bytes(4)
        record = {"pid": 42, "active_ms": 1_500_000, "paused_ms": 4_000,
                  "frames": {name: hashlib.sha256(image).hexdigest() for name in journal.READING_FRAMES}}
        host = journal.ReadingHost("never-executed", "isolated", Path("."), 1)
        with tempfile.TemporaryDirectory() as tmp, patch.object(host, "call") as call:
            folder = Path(tmp)
            elapsed = folder / "elapsed.json"
            elapsed.write_bytes(raw({"pid": 42, "elapsed_seconds": 1501}))
            with self.assertRaises(Failed):
                host.check_output(self.run, record, folder)
            call.assert_not_called()
            elapsed.write_bytes(raw({"pid": 42, "elapsed_seconds": 1505}))
            call.return_value.stdout = image
            host.check_output(self.run, record, folder)
            self.assertEqual(len(journal.READING_FRAMES), len(list(folder.glob("*.png"))))
            record["frames"][journal.READING_FRAMES[0]] = "e" * 64
            with self.assertRaises(Failed):
                host.check_output(self.run, record, folder)

    def test_pressure_requires_both_short_journeys_and_every_declared_case(self):
        classes = tuple(sorted(admission.PRESSURE_CLASSES))
        self.assertEqual(6, len(set(classes)))
        expected = admission.declared_cases(classes)
        self.assertEqual(2, len(admission.PRESSURE_REQUIRED))
        self.assertLess(admission.PRESSURE_REQUIRED, expected)
        with tempfile.TemporaryDirectory() as tmp, patch.object(admission, "is_k60_serial", return_value=False), \
                patch.object(admission.Gate, "run_targeted") as original:
            gate = admission.PressureGate(Path(tmp))
            gate.serial = "synthetic"
            args = ([], [], Path(tmp) / "discovery.log")
            for missing in (*admission.PRESSURE_REQUIRED, next(iter(expected - gate.required))):
                with self.assertRaises(Failed):
                    gate.run_targeted(classes, expected - {missing}, *args)
            with self.assertRaises(Failed):
                gate.run_targeted(classes[:-1], expected, *args)
            original.assert_not_called()
            gate.run_targeted(classes, expected, *args)
            original.assert_called_once_with(classes, expected, *args)

    def test_pressure_manifest_and_two_separate_journeys_grant_no_restart(self):
        section = ('E: instrumentation\n  A: android:name(1)="{}"\n  A: android:targetPackage(2)="' +
                   TARGET + '"\n  A: android:targetProcesses(3)="' + TARGET + '"\n')
        base = "".join(section.format(name) for name in ("com.dayforge.HiltTestRunner", *admission.P4_DRIVERS.values()))
        driver = section.format(admission.PRESSURE_DRIVER)
        admission.verify_manifest(base + driver, True, True)
        for bad in (base, base + 2 * driver, base + driver.replace(TARGET, "other")):
            with self.assertRaises(Failed):
                admission.verify_manifest(bad, True, True)
        groups = {key: list(host.phases) for key, host in journal.HOSTS.items()}
        for group in groups:
            for profile in admission.PROFILES:
                if (profile == admission.PRESSURE) != group.startswith("pressure-"):
                    with self.assertRaises(Failed):
                        journal.selected_host({"format": profile, "groups": groups}, group)
        for phase in ("add", "unknown"):
            group = "pressure-" + phase
            profile = {"format": admission.PRESSURE, "groups": groups}
            host = journal.selected_host(profile, group)
            self.assertEqual((phase,), host.phases)
            self.assertEqual(1800, host.seconds + 240)
            self.assertEqual(journal.TEST + "/" + admission.PRESSURE_DRIVER, host.component)
            with self.assertRaises(Failed):
                journal.selected_host(dict(profile, groups={group: ["add", "unknown"]}), group)

    def test_pressure_terminal_binds_one_clean_process_and_one_case(self):
        host = journal.PressureHost("never-executed", "isolated", Path("."), 1)
        record = {"run": self.run, "nonce": self.nonce, "pid": 42, "phase": "add", "cleaned": True,
                  "elapsed_ms": 350_000, "journey": {}}
        args = (self.run, self.nonce, 42)
        with patch.object(journal, "validate_pressure") as validate:
            for changes in ({"pid": 43}, {"nonce": self.run}, {"run": self.nonce}, {"phase": "unknown"},
                            {"cleaned": 1}, {"elapsed_ms": 0}, {"elapsed_ms": 1_500_001}):
                with self.assertRaises(Failed):
                    host.validate(raw(dict(record, **changes)), *args, [])
            with self.assertRaises(Failed):
                host.validate(raw(record), *args, [record])
            validate.assert_not_called()
            self.assertEqual((record, hashlib.sha256(raw(record)).hexdigest()), host.validate(raw(record), *args, []))
            validate.assert_called_once_with("add", record)
            validate.side_effect = Failed("Unknown did not retain its problem")
            other = journal.UnknownPressureHost("never-executed", "isolated", Path("."), 1)
            with self.assertRaises(Failed):
                other.validate(raw(dict(record, phase="unknown")), *args, [])
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            for elapsed, sample in ((349, 100), (351, 351_000), (351, 349_000)):
                journal.save(folder / "elapsed.json", {"pid": 42, "elapsed_seconds": elapsed})
                journal.save(folder / "progress.json", [{"elapsed_ms": sample}])
                if elapsed == 349 or sample == 351_000:
                    with self.assertRaises(Failed):
                        host.check_output(self.run, record, folder)
                else:
                    host.check_output(self.run, record, folder)
