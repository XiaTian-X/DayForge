"""Freeze the selected P3/P4 inputs, run the ordinary Android gate and recheck its exact original evidence."""
import argparse
import json
import os
from pathlib import Path
import re
import signal
import subprocess
import sys
import zipfile

from tools.check_android_results import read_cases
from tools.companion_full_recovery import RecoveryUnsafe
from tools.companion_full_shards import is_k60_serial
from tools.companion_k60_permission import prepare_popup
from tools.run_android_tests import Gate, digest, discover, verification_lock
from tools.run_command_process_gates import ADMISSION_BUILD_INPUTS, TARGET, TEST, require, save, sha
from tools.run_companion_switch_restart import assert_absent, frozen_copy

ROOT = Path(__file__).resolve().parents[1]
DRIVER = "com.dayforge.CompanionJournalProcessDriver"
DRIVER_SOURCE = "android/app/src/androidTest/java/" + DRIVER.replace(".", "/") + ".kt"
PHASES = ("confirm", "wear", "correct", "restore")
PACKAGES = (TARGET, TEST)
CLASSES = tuple("com.dayforge." + cls for cls in (
    "data.repository.NextRoundOperationStoreTest", "data.repository.NextStructuralCausalStoreTest",
    "data.repository.NextRecoveryStructuralLineageTest", "data.repository.NextReplicaBusinessProofReaderTest",
    "data.repository.NextRestartWorkflowTest", "data.repository.CompanionAlbumHistoryTest",
    "data.repository.CompanionConfirmationTest", "ui.screens.settings.companion.CompanionJournalPhysicalTest",
    "ui.screens.settings.companion.CompanionJournalReopenTest",
))
P4_DRIVERS = {
    "journal": DRIVER, "continuity": "com.dayforge.CompanionContinuityProcessDriver",
    "reading": "com.dayforge.CompanionLongReadingDriver",
}
READING_CLASSES = tuple("com.dayforge." + cls for cls in (
    "data.repository.NextTimerWriterTest",
    "data.repository.TimerProjectionConsumerTest",
    "data.repository.TimerCompletionFollowUpTest",
    "domain.service.TimerServicePersistenceTest",
    "data.repository.CompletionActionSnapshotTest",
    "data.repository.CheckProjectionConsumerTest",
    "data.repository.CountRoundConsumerTest",
    "ui.CheckCompanionFirstReadPhysicalTest",
    "ui.CompanionNavigationJourneyTest",
    "ui.companion.TimerGrowthStopPhysicalTest",
    "ui.companion.CompanionContinuityPhysicalTest",
    "ui.companion.CompanionMotionPhysicalTest",
    "ui.companion.CompanionInquiryPhysicalTest",
    "ui.companion.CompanionCastPhysicalTest",
    "ui.companion.CompanionInteractionPhysicalTest",
    "ui.companion.CompanionCountReadingCardTest",
    "ui.companion.CompanionProgressReadTest",
    "ui.companion.CompanionLinesTest",
    "ui.screens.dashboard.DashboardViewModelTest",
    "ui.screens.nested.NestedViewModelTest",
))
P4_CLASSES = CLASSES + READING_CLASSES
JOURNAL = "p3-journal-restart/v1"
CONTINUITY = "p4-companion/v2"
FIRST = "p4-ordinary-first/v1"
SECOND_CLASSES = ("com.dayforge.ui.CheckCompanionFirstReadPhysicalTest",
                  "com.dayforge.ui.companion.CompanionInquiryPhysicalTest")
FIRST_CLASSES = tuple(c for c in P4_CLASSES if c not in SECOND_CLASSES)
PART_SECONDS = 7200
READING = "p4-reading-only/v1"
PRESSURE = "p4-pressure-only/v1"
PRESSURE_DRIVER = "com.dayforge.CompanionPressureDriver"
PRESSURE_CLASSES = SECOND_CLASSES + tuple("com.dayforge.ui." + name for name in (
    "InFlightActionsTest", "companion.CompanionResultHeaderTest",
    "screens.dashboard.DashboardViewModelTest", "screens.nested.NestedViewModelTest",
))
PRESSURE_REQUIRED = {
    ("com.dayforge.ui.CheckCompanionFirstReadPhysicalTest", method) for method in (
        "homeRepeatedCountsKeepAnOlderCheckReachable", "homeLastCountLostAtEndKeepsItsOwnInspection",
    )
}

REQUIRED = {
    ("com.dayforge.data.repository.NextStructuralCausalStoreTest",
     "oneTransactionCapturesThirtyTwoOrderedOriginsWithoutGuessingIntermediateProjection"),
    ("com.dayforge.data.repository.NextRestartWorkflowTest",
     "realConfirmationsRemainDistinctAfterColdOpenTwoRestartsAndReplacementAck"),
    ("com.dayforge.ui.screens.settings.companion.CompanionJournalReopenTest",
     "unreadSecondConfirmationSurvivesChangingClerksAndReopeningWithOneSharedLeaf"),
}


READING_REQUIRED = {
    ("com.dayforge.ui.CompanionNavigationJourneyTest",
     "originalCountdownControlsPauseResumeAndExpireOnceInTheSameSession"),
    ("com.dayforge.ui.CompanionNavigationJourneyTest",
     "originalControlsKeepOneAccountAndOneTimerAcrossTheCompanionJourney"),
    ("com.dayforge.ui.companion.CompanionMotionPhysicalTest",
     "longReadingSurvivesRepeatedQuestionsAndAConcurrentCountWithoutReplayingOldMotion"),
} | {
    ("com.dayforge.ui.CheckCompanionFirstReadPhysicalTest", page + pair + order)
    for page in ("home", "goals")
    for pair in ("CheckCheck", "CheckCount", "CountCheck", "CountCount")
    for order in ("AAA", "ABB", "BAB", "BBA")
} | {
    ("com.dayforge.ui.companion.CompanionContinuityPhysicalTest", test) for test in (
        "homeDialogKeepsTheOriginalQuestionAvailableButRetiresOldControls",
        "goalDialogKeepsTheOriginalQuestionAvailableButRetiresOldControls",
        "countAdmittedBehindDialogCanBeAskedOnlyUsingTheNewWindowAndOriginalCommand",
        "coveredCountStartsAFreshSummaryWithoutIncludingPreDialogAdditions",
        "secondAdmissionDuringDialogRestoresTheLatestWaitingCardAndBusyPoseOnly",
        "laterCountCanBeAskedAfterItsOriginalLazyRowHasLeftAndReturned",
        "replacementSourceDuringCoverCannotRestoreAPreviousWrite",
        "twoLateAdmissionsCannotReviveAnEndingAfterATimerQuestionButANewPairCan",
        "terminalCannotInheritTheOldGroupsPoseOrItsAside",
    )
} | {
    ("com.dayforge.data.repository.NextTimerWriterTest", test) for test in (
        "missingProofWaitsForRealPublicationThenRecoversTheSameRunningSession",
        "newerControlCannotBeBorrowedByADifferentSequenceOfTheSameSession",
        "legacyProofFailureCanRecoverWithoutReopeningThePage",
    )
}


P4_REQUIRED = REQUIRED | READING_REQUIRED | {
    ("com.dayforge.domain.service.TimerServicePersistenceTest",
     "legacySwitchAndOrdinaryAppDiscardRetainExactSessionsAndRejectIdOnlyColdDialog"),
}


def sources():
    paths = {ROOT / p for p in ADMISSION_BUILD_INPUTS}
    for relative in ("android/app/src", "android/app/schemas", "android/gradle", "contracts", "docs/designs/examples"):
        base = ROOT / relative
        require(base.is_dir() and not base.is_symlink(), "Missing or linked Android input")
        for path in base.rglob("*"):
            require(not path.is_symlink(), "Linked source")
            if path.is_file():
                paths.add(path)
    paths.update((ROOT / "tools").glob("*.py"))
    paths.update(ROOT / name for name in ("android/gradlew", "android/settings.gradle.kts",
                 "android/compiler-warning-budget.json", "android/app/lint-baseline.xml", "tools/verify"))
    require(ROOT / DRIVER_SOURCE in paths, "Missing journal instrument")
    require(all(p.is_file() and p.resolve() == p for p in paths), "Missing or linked build input")
    return {str(p.relative_to(ROOT)): sha(p) for p in sorted(paths)}


def physical():
    requested = os.environ.get("ANDROID_SERIAL", "")
    require(requested and not any(ch.isspace() for ch in requested), "Select one authorized phone")
    actual = subprocess.check_output([sys.executable, "-m", "tools.check_android_device"],
                                     cwd=ROOT, text=True, timeout=30).strip()
    require(actual == requested, "Physical serial changed")
    return actual


def verify_manifest(text, p4=False, pressure=False):
    drivers = tuple(P4_DRIVERS.values()) if p4 else (DRIVER,)
    if pressure:
        drivers += (PRESSURE_DRIVER,)
    for instrument in ("com.dayforge.HiltTestRunner", *drivers):
        matches = []
        for section in re.split(r"(?m)^\s*E: ", text):
            if section.split(maxsplit=1)[:1] != ["instrumentation"]:
                continue
            fields = dict(re.findall(r'android:(name|targetPackage|targetProcesses)\([^)]*\)="([^"]+)"', section))
            if fields.get("name") == instrument:
                matches.append((fields.get("targetPackage"), fields.get("targetProcesses")))
        require(matches == [(TARGET, TARGET)], "Missing or misdirected testbed instrumentation")


def inspect(path, package, p4=False, pressure=False):
    sdk = Path(os.environ.get("ANDROID_HOME") or os.environ["ANDROID_SDK_ROOT"]) / "build-tools/36.0.0"

    def check(*args):
        return subprocess.check_output(args, text=True, timeout=30)

    badge = check(sdk / "aapt", "dump", "badging", path)
    require(re.findall(r"^package: name='([^']+)'", badge, re.M) == [package], "Wrong package")
    info = check(sdk / "apksigner", "verify", "--print-certs", path)
    cert = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]{64})$", info, re.M)
    require(len(cert) == 1, "Expected one APK signer")
    if package == TEST:
        verify_manifest(check(sdk / "aapt", "dump", "xmltree", path, "AndroidManifest.xml"), p4, pressure)
        with zipfile.ZipFile(path) as apk:
            schemas = "com.dayforge.data.local.HabitDatabase/"
            prefix = "assets/" + schemas
            versions = [int(p[len(prefix):-5]) for p in apk.namelist()
                        if p.startswith(prefix) and p.endswith(".json")]
            require(max(versions) == 22 and apk.read(prefix + "22.json") ==
                    (ROOT / "android/app/schemas" / schemas / "22.json").read_bytes(), "Schema mismatch")
    return {"sha256": digest(path), "signer": cert[0]}


def declared_cases(classes):
    # These fixed suites are non-parameterized. Reject a missing declaration
    # even if both runner discovery and execution silently omitted the same case.
    cases = set()
    for cls in classes:
        path = ROOT / "android/app/src/androidTest/java" / (cls.replace(".", "/") + ".kt")
        body = path.read_text()
        names = re.findall(r"@Test(?:\([^)]*\))?\s+fun\s+([a-zA-Z_][a-zA-Z_0-9]*)\s*\(", body)
        require(names and len(names) == len(set(names)) == len(re.findall(r"@Test\b", body)),
                "Cannot verify all Android declarations in " + cls)
        cases.update((cls, name) for name in names)
    return cases


def split_plan(first_id, sources_sha):
    require(re.fullmatch("[a-f0-9]{32}", first_id) and re.fullmatch("[a-f0-9]{64}", sources_sha),
            "Invalid P4 series identity")
    require(len(set(P4_CLASSES)) == 29 and len(FIRST_CLASSES) == 27 and len(SECOND_CLASSES) == 2
            and not set(FIRST_CLASSES).intersection(SECOND_CLASSES)
            and set(FIRST_CLASSES).union(SECOND_CLASSES) == set(P4_CLASSES), "Incomplete P4 class partition")
    return {"series": first_id, "sources_sha256": sources_sha, "seconds": PART_SECONDS,
            "first": sorted(FIRST_CLASSES), "second": sorted(SECOND_CLASSES)}


def check_ordinary(run, pair, profile=JOURNAL):
    gate = FirstGate if profile == FIRST else PROFILES[profile]
    classes = gate.prerequisites
    data = json.loads((run / "targeted.json").read_bytes())
    report = run / "targeted-results"
    actual, errors = read_cases(report)
    expected = discover((run / "discovery.log").read_text())
    if profile in (FIRST, CONTINUITY, PRESSURE):
        budget = json.loads((run / "targeted-budget.json").read_bytes())
        require(data["command_timeout_seconds"] == budget["command_timeout_seconds"] ==
                budget["gradle_timeout_seconds"] == PART_SECONDS and budget["case_timeout_msec"] == 150_000
                and budget["build_timeout_seconds"] == 3600 and expected == declared_cases(classes),
                "Wrong P4 part budget or incomplete discovery")
    require(not errors and expected == actual and gate.required <= actual and
            data["discovered_cases"] == sorted(map(list, actual)) and data["cases"] == len(actual) and
            data["selected_classes"] == sorted(classes) and {cls for cls, _ in actual} == set(classes),
            "Incomplete journal prerequisites or mismatched discovery")
    require(data["status"] == "targeted_complete" and data["scope"] == "targeted"
            and data["apk_sha256"] == [pair[p]["sha256"] for p in PACKAGES]
            and data["discovery_sha256"] == digest(run / "discovery.log"), "Wrong ordinary artifacts")
    xml = {str(p.relative_to(run)): digest(p) for p in report.glob("TEST-*.xml")}
    coverage = list((run / "targeted-coverage").rglob("*.ec"))
    require(data["test_reports_sha256"] == xml and len(coverage) == 1 and
            data["coverage_inputs_sha256"] == [digest(coverage[0])], "Ordinary XML or coverage changed")
    for index in (0, 1):
        require("Success" in (run / f"install-{index}.log").read_text().splitlines(), "Install failed")
    proofs = {name: digest(run / name) for name in (
        "targeted.json", "build-budget.json", "targeted-budget.json", "install-0.log", "install-1.log",
        "build.log", "compiler.log", "targeted.log")}
    for package in PACKAGES:
        for check in ("absent", "pidof"):
            path = run / f"ordinary-{check}-{package}.log"
            require(not path.is_symlink() and not path.read_bytes(), "Missing clean ordinary package or PID proof")
            proofs[path.name] = sha(path)
    if is_k60_serial(json.loads((run / "sources.json").read_bytes())["serial"]):
        name = "journal-permission/ready.json"
        ready = json.loads((run / name).read_bytes())
        require(ready["mode"] == "allow" and ready["run"] == run.name and ready["scope"] == "journal"
                and ready["operation"] == 10021 and ready["user"] == 0 and ready["package"] == TARGET
                and ready["installed"]["sha256"] == pair[TARGET]["sha256"], "K60 package proof mismatch")
        proofs[name] = digest(run / name)
        proofs["popup"] = digest(run / "journal-permission/final-appop.log")
    return proofs


def candidate(run, serial, profile=JOURNAL):
    require(run.resolve() == run and not any(p.is_symlink() for p in run.rglob("*")),
            "Linked evidence directory or file")
    files = sources()
    require(json.loads((run / "sources.json").read_bytes()) == {"serial": serial, "files": files},
            "Frozen source or device changed")
    pair = {p: inspect(run / "archive" / (p + ".apk"), p, profile != JOURNAL, profile == PRESSURE)
            for p in PACKAGES}
    require(pair[TARGET]["signer"] == pair[TEST]["signer"], "APK signers differ")
    record = {"format": profile, "ordinary_run": run.name, "serial": serial,
              "sources_sha256": digest(run / "sources.json"), "packages": pair,
              "ordinary": check_ordinary(run, pair, profile)}
    if profile in (FIRST, CONTINUITY):
        plan_file = run / "p4-plan.json"
        plan = json.loads(plan_file.read_bytes())
        if profile == FIRST:
            require(plan == split_plan(run.name, record["sources_sha256"]), "First P4 plan changed")
        else:
            first_id = plan["series"]
            require(first_id != run.name and plan == split_plan(first_id, record["sources_sha256"]),
                    "Second P4 plan changed")
            first = run.parent / first_id
            original = verify_first(first, serial)
            require(original["packages"] == pair and original["sources_sha256"] == record["sources_sha256"]
                    and original["plan_sha256"] == digest(plan_file), "Different APK, source or plan across P4 parts")
            link = run / "p4-start.json"
            require(json.loads(link.read_bytes()) == part_link(first, run.name), "Second run did not start with this first part")
            record.update(first=original, first_sha256=digest(first / "p4-part.json"), link_sha256=digest(link))
        record.update(plan_sha256=digest(plan_file))
    if profile in (JOURNAL, CONTINUITY):
        record.update(driver_sha256=files[DRIVER_SOURCE], phases=list(PHASES))
    if profile == CONTINUITY:
        from tools.companion_continuity_evidence import CONTINUITY_PHASES
        record.update(groups={"journal": list(PHASES), "continuity": list(CONTINUITY_PHASES), "reading": ["reading"]},
                      drivers={k: files["android/app/src/androidTest/java/" + v.replace(".", "/") + ".kt"]
                               for k, v in P4_DRIVERS.items()})
    elif profile == READING:
        # This driver's single normal terminal has no signal path. A reading-only
        # record names neither process driver, even though both are in the APK.
        name = P4_DRIVERS["reading"].replace(".", "/")
        record.update(groups={"rehearsal": ["reading"]},
                      drivers={"reading": files["android/app/src/androidTest/java/" + name + ".kt"]})
    elif profile == PRESSURE:
        name = PRESSURE_DRIVER.replace(".", "/")
        record.update(groups={"pressure-add": ["add"], "pressure-unknown": ["unknown"]},
                      drivers={"pressure": files["android/app/src/androidTest/java/" + name + ".kt"]})
    return record


def part_link(first, second_id):
    return {"first": first.name, "second": second_id, "first_sha256": digest(first / "p4-part.json")}


def verify_first(first, serial):
    require(re.fullmatch("[a-f0-9]{32}", first.name) and first.is_dir(), "Missing first P4 part")
    original = candidate(first, serial, FIRST)
    require(json.loads((first / "p4-part.json").read_bytes()) == original, "First P4 part evidence changed")
    return original


def admit(run, pin, serial):
    path = run / "journal-admission.json"
    require(re.fullmatch("[a-f0-9]{64}", pin) and digest(path) == pin, "Admission pin mismatch")
    record = json.loads(path.read_bytes())
    require(record.get("format") in PROFILES, "Unrecognized companion admission")
    current = candidate(run, serial, record["format"])
    require(record == current, "Independent journal admission no longer matches")
    return record


class JournalGate(Gate):
    prerequisites = CLASSES
    required = REQUIRED

    def run_targeted(self, classes, expected, apks, hashes, discovery_log):
        require(classes == tuple(sorted(self.prerequisites)) and self.required <= expected, "Incomplete journal discovery")
        if is_k60_serial(self.serial):
            require(hashes == [digest(path) for path in apks], "APK drift before K60 preparation")
            try:
                prepare_popup(self, "journal-permission", apks[0], hashes, 1800, {"scope": "journal"})
            except RecoveryUnsafe:
                self.owned_device = False
                raise
        super().run_targeted(classes, expected, apks, hashes, discovery_log)


class FirstGate(JournalGate):
    prerequisites = FIRST_CLASSES
    required = {case for case in P4_REQUIRED if case[0] in FIRST_CLASSES}


class ContinuityGate(JournalGate):
    prerequisites = SECOND_CLASSES
    required = {case for case in P4_REQUIRED if case[0] in SECOND_CLASSES}

    def apks(self):
        paths = super().apks()
        require([digest(path) for path in paths] == self.first_hashes, "APK changed before P4 installation")
        return paths

    def run_targeted(self, classes, expected, apks, hashes, discovery_log):
        require(hashes == self.first_hashes, "First and second P4 APKs differ")
        super().run_targeted(classes, expected, apks, hashes, discovery_log)


class ReadingGate(JournalGate):
    prerequisites = READING_CLASSES
    required = READING_REQUIRED


class PressureGate(JournalGate):
    prerequisites = PRESSURE_CLASSES
    required = PRESSURE_REQUIRED | {case for case in P4_REQUIRED if case[0] in PRESSURE_CLASSES}

    def run_targeted(self, classes, expected, apks, hashes, discovery_log):
        require(expected == declared_cases(self.prerequisites), "Incomplete pressure discovery")
        super().run_targeted(classes, expected, apks, hashes, discovery_log)


PROFILES = {JOURNAL: JournalGate, CONTINUITY: ContinuityGate, READING: ReadingGate, PRESSURE: PressureGate}


def prepare(profile=JOURNAL, first_id=None):
    with verification_lock():
        serial = physical()
        gate_type = FirstGate if profile == FIRST else PROFILES[profile]
        gate = gate_type(ROOT, build_timeout=3600)
        if profile in (FIRST, CONTINUITY, PRESSURE):
            require(gate.targeted_timeout_seconds == PART_SECONDS, "Use the fixed 7200 s P4 part budget")
            assert_absent(gate, "before-part")
        print("Journal ordinary evidence", gate.run, flush=True)
        save(gate.run / "sources.json", {"serial": serial, "files": sources()})
        current = digest(gate.run / "sources.json")
        if profile == FIRST:
            save(gate.run / "p4-plan.json", split_plan(gate.run.name, current))
        if profile == CONTINUITY:
            require(first_id and re.fullmatch("[a-f0-9]{32}", first_id), "Expected a first P4 report ID")
            first = gate.run.parent / first_id
            original = verify_first(first, serial)
            require(original["sources_sha256"] == current, "Different serial or source before part two")
            gate.first_hashes = [original["packages"][p]["sha256"] for p in PACKAGES]
            save(gate.run / "p4-plan.json", split_plan(first.name, current))
            save(gate.run / "p4-start.json", part_link(first, gate.run.name))
        try:
            gate.run_gate(classes=gate.prerequisites)
        except BaseException as failure:
            try:
                gate.cleanup()
                assert_absent(gate, "ordinary")
            except BaseException as cleanup:
                failure.add_note(f"Ordinary cleanup also failed: {cleanup}")
            raise
        gate.cleanup()
        assert_absent(gate, "ordinary")
        gate.finish()
        archive = gate.run / "archive"
        archive.mkdir()
        for p, apk in zip(PACKAGES, gate.apks(), strict=True):
            frozen_copy(apk, archive / (p + ".apk"))
        if profile == FIRST:
            save(gate.run / "p4-part.json", candidate(gate.run, serial, FIRST))
            print("First P4 part verified, no admission. Continue with --finish-p4", gate.run.name)
            return
        save(gate.run / "journal-admission.json", candidate(gate.run, serial, profile))
        print("Awaiting independent review of", gate.run / "journal-admission.json")


def interrupt(_signum, _frame):
    raise KeyboardInterrupt


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, interrupt)
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--p4", dest="profile", action="store_const", const=FIRST,
                      help="Start the two-part P4 plan with all P3 prerequisites")
    mode.add_argument("--finish-p4", metavar="FIRST_RUN_ID", help="Recheck part one and run the two remaining classes")
    mode.add_argument("--reading-only", dest="profile", action="store_const", const=READING,
                      help="Only the single-process rehearsal. Cannot authorize a process interruption.")
    mode.add_argument("--pressure-only", dest="profile", action="store_const", const=PRESSURE,
                      help="Only the two independent single-process repeated-count journeys.")
    args = parser.parse_args()
    prepare(CONTINUITY if args.finish_p4 is not None else (args.profile or JOURNAL), args.finish_p4)
