"""Host tests for the fixed budgets, evidence retention, and restart boundaries. No Android execution."""

import hashlib
import json
import os
import tempfile
import time
import unittest
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path
from unittest.mock import patch

from tools import companion_full_shards as shards
from tools.run_android_tests import COMPONENT, COVERAGE_INPUT, RESULTS, Gate, digest
from tools.tests.test_android_shards import discovery


class ShardGate(Gate):
    def __init__(self, repo):
        super().__init__(repo)
        self.calls = []
        self.original = {}
        self.mode = "pass"
        self.bad_hash = False
        (self.run / "session.json").write_text(
            json.dumps({"session_id": "this-session", "android_tree": "this-tree"})
        )
        for i in range(3):
            cases = {(f"com.dayforge.Test{i}", n) for n in ("a", "b")} | {
                (shards.C25, f"worker{i}")
            }
            log = self.run / f"partition-{i}.log"
            log.write_text(discovery(sorted(cases)))
            self.original[i] = (cases, log)
        (self.run / "discovery.log").write_text(
            discovery(sorted(set.union(*(c for c, _ in self.original.values()))))
        )
        for package, rel in zip(
            shards.PACKAGES, ("deviceTest", "androidTest/deviceTest"), strict=True
        ):
            directory = self.build / "outputs/apk" / rel
            directory.mkdir(parents=True)
            with zipfile.ZipFile(directory / "fixture.apk", "w") as apk:
                apk.writestr("classes.dex", b"$jacocoInit" + package.encode())
            (directory / "output-metadata.json").write_text(
                json.dumps(
                    {
                        "applicationId": package,
                        "elements": [{"outputFile": "fixture.apk"}],
                    }
                )
            )

    def execute(self, name, argv, timeout=120):
        self.calls.append((name, argv, timeout))
        log = self.run / (name + ".log")
        if name.startswith("ordinary-badging-"):
            log.write_text(
                "package: name='" + name.removeprefix("ordinary-badging-") + "'\n"
            )
        elif name.startswith("ordinary-signing-"):
            log.write_text("Signer #1 certificate SHA-256 digest: " + "a" * 64 + "\n")
        elif name.startswith("ordinary-manifest-"):
            log.write_text(
                'E: instrumentation (line=13)\n  A: "com.dayforge.HiltTestRunner"\n  A: "com.dayforge.testbed"\n'
                if name.endswith(".test")
                else '"androidx.work.WorkManagerInitializer"\n'
            )
        elif "connectedDeviceTestAndroidTest" in argv:
            i = int(name[-1])
            cases = sorted(self.original[i][0] - {(shards.C25, f"worker{i}")})
            log.write_text("Starting 2 tests on MI 6 - 15\n")
            if self.mode != "never_started":
                with log.open("a") as output:
                    output.write(
                        "MI 6 - 15 Tests 1/2 completed. (0 skipped) (0 failed)\n"
                    )
                end = time.monotonic() + 3
                while not (self.run / f"{name}-installed.json").exists():
                    if time.monotonic() >= end:
                        raise RuntimeError("Host sample did not finish")
                    time.sleep(0.005)
            failed = self.mode == "business_red"
            root = ET.Element(
                "testsuite",
                tests="2",
                failures=str(int(failed)),
                errors="0",
                skipped="0",
            )
            for cls, method in cases:
                row = ET.SubElement(
                    root, "testcase", classname=cls, name=method, time="1.5"
                )
                if failed and method == "b":
                    ET.SubElement(
                        row, "failure"
                    ).text = "java.lang.AssertionError: original assertion\n"
            directory = self.build / RESULTS
            directory.mkdir(parents=True)
            data = ET.tostring(root, encoding="unicode")
            if self.mode == "disconnected":
                data = data[: data.index("<testcase", data.index("<testcase") + 1)]
            (directory / "TEST-MI 6.xml").write_text(data)
            if self.mode != "disconnected":
                folder = self.build / COVERAGE_INPUT
                folder.mkdir(parents=True)
                (folder / "coverage.ec").write_bytes(b"instance coverage")
                with log.open("a") as output:
                    output.write("Finished 2 tests on MI 6 - 15\n")
                    if self.mode == "runner_crash":
                        output.write(
                            "Test run failed to complete: Instrumentation process crashed.\n"
                        )
            if failed or self.mode == "disconnected":
                with log.open("a") as output:
                    output.write(
                        "There were failing tests.\n"
                        if failed
                        else "Device disconnected.\n"
                    )
                raise ValueError(f"Command failed (1); see {log}")
        else:
            raise AssertionError(f"Unexpected command: {name}")
        return log

    def adb_command(self, name, *args, timeout=120):
        self.calls.append((name, list(args), timeout))
        log = self.run / (name + ".log")
        if "instrument" in args:
            i = int(args[args.index("shardIndex") + 1])
            cases = {c for c in self.original[i][0] if c[0] != shards.C25}
            if self.mode == "wrong_discovery":
                cases.add((shards.C25, f"worker{i}"))
            log.write_text(discovery(sorted(cases)))
        elif args == shards.K60_POPUP_QUERY:
            log.write_text("10021: ignore\n")
        elif "pidof" in args:
            log.write_text("1234\n")
        elif "path" in args:
            log.write_text("package:/data/app/" + args[-1] + "/base.apk\n")
        elif "sha256sum" in args:
            package = Path(args[-1]).parent.name
            index = shards.PACKAGES.index(package)
            sha = "0" * 64 if self.bad_hash else digest(self.apks()[index])
            log.write_text(sha + "  " + args[-1] + "\n")
        else:
            raise AssertionError(args)
        return log


class CompanionFullShardsTest(unittest.TestCase):
    def setUp(self):
        cwd = self.enterContext(tempfile.TemporaryDirectory())
        repo = Path(cwd).resolve()
        self.enterContext(
            patch.dict(
                os.environ,
                {
                    "ANDROID_SERIAL": "one-phone",
                    "ANDROID_HOME": str(repo),
                    "GRADLE_USER_HOME": str(repo / "gradle"),
                },
                clear=True,
            )
        )
        self.enterContext(patch.object(shards, "MI6_SERIAL", "one-phone"))
        self.enterContext(patch.object(shards, "PROGRESS_POLL_SECONDS", 0.005))
        self.gate = ShardGate(repo)
        self.hashes = shards.archive_ordinary_apks(self.gate)

    def discover(self):
        return shards.discover_ordinary(self.gate, self.gate.original, self.hashes)

    def run_one(self, i, ordinary, mode="pass"):
        self.gate.mode = mode
        return shards.run_ordinary_shard(self.gate, i, ordinary, self.hashes, [])

    def test_sealed_image_and_every_filtered_identity_must_match_native_admission(self):
        self.assertEqual(self.hashes, shards.archive_ordinary_apks(self.gate))
        manifest = json.loads(
            (self.gate.run / "ordinary-apks/manifest.json").read_text()
        )
        for pkg in shards.PACKAGES:
            row = manifest["packages"][pkg]
            self.assertEqual(row["sha256"], digest(self.gate.run / row["path"]))
            self.assertEqual("a" * 64, row["certificate_sha256"])
        ordinary = self.discover()
        for i in range(3):
            cases, log = ordinary[i]
            self.assertEqual(
                {row for row in self.gate.original[i][0] if row[0] != shards.C25}, cases
            )
            _, args, timeout = next(c for c in self.gate.calls if c[0] == log.stem)
            self.assertEqual(150, timeout)
            self.assertEqual(COMPONENT, args[-1])
            for key, val in {
                "log": "true",
                "numShards": "3",
                "shardIndex": str(i),
                "notClass": shards.C25,
                "timeout_msec": "150000",
            }.items():
                pos = args.index(key)
                self.assertEqual(["-e", key, val], args[pos - 1 : pos + 2])
        count = len(self.gate.calls)
        self.assertEqual(ordinary, self.discover())
        self.assertEqual(count, len(self.gate.calls))
        self.gate.apks()[0].write_bytes(b"changed source")
        with self.assertRaisesRegex(ValueError, "admitted APKs"):
            self.discover()

    def test_wrong_native_discovery_stops_before_the_first_actual_shard(self):
        self.gate.mode = "wrong_discovery"
        with self.assertRaisesRegex(ValueError, "discovery missing"):
            self.discover()
        self.assertFalse((self.gate.run / "shard-0-started.json").exists())
        self.assertTrue((self.gate.run / "ordinary-partition-0.log").is_file())

    def test_complete_assertion_failure_and_later_shards_keep_real_exit_and_each_budget(
        self,
    ):
        ordinary = self.discover()
        first = self.run_one(0, ordinary, "business_red")
        self.assertEqual(
            ("assertion_failed", 1, [], []),
            (
                first["status"],
                first["gradle_exit_code"],
                first["missing"],
                first["issues"],
            ),
        )
        self.assertEqual(
            "java.lang.AssertionError",
            first["case_failures"][0]["outcomes"][0]["exception"],
        )
        for i, budget in enumerate((51300, 57000, 47100)):
            result = first if i == 0 else self.run_one(i, ordinary)
            self.assertEqual(
                "assertion_failed" if i == 0 else "passed", result["status"]
            )
            call = next(c for c in self.gate.calls if c[0] == f"shard-{i}")
            self.assertEqual(result["command"], call[1])
            self.assertEqual(
                (budget, budget, budget),
                (
                    call[2],
                    result["command_timeout_seconds"],
                    result["gradle_timeout_seconds"],
                ),
            )
            self.assertIn(shards.PREFIX + "notClass=" + shards.C25, call[1])
            self.assertNotIn(shards.PREFIX + "class=" + shards.C25, call[1])
            self.assertIn(shards.PREFIX + "log=false", call[1])
            self.assertIn(shards.PREFIX + "timeout_msec=150000", call[1])
            self.assertEqual("1234", result["installed_sample"]["pid"])
            self.assertEqual(1, len(result["xml_sha256"]))
            self.assertEqual(1, len(result["coverage_sha256"]))
        calls = len(self.gate.calls)
        self.assertEqual(first, self.run_one(0, ordinary))
        self.assertEqual(calls, len(self.gate.calls))
        (self.gate.run / next(iter(first["xml_sha256"]))).write_text("replaced capture")
        with self.assertRaisesRegex(ValueError, "evidence changed"):
            self.run_one(0, ordinary)

    def test_k60_uses_its_own_budget_and_retains_failed_shard_across_resume(self):
        serial = "fixture-k60"
        self.enterContext(patch.dict(os.environ, ANDROID_SERIAL=serial))
        self.enterContext(patch.object(shards, "K60_SERIAL_SHA256", hashlib.sha256(serial.encode()).hexdigest()))
        self.gate.serial = serial
        ordinary = self.discover()
        for index in range(3):
            receipt = self.run_one(index, ordinary, "business_red" if index == 1 else "pass")
            self.assertEqual("assertion_failed" if index == 1 else "passed", receipt["status"])
            budget = (32400, 36000, 32400)[index]
            self.assertEqual((budget, budget, 150000), (receipt["command_timeout_seconds"],
                             receipt["gradle_timeout_seconds"], receipt["case_timeout_msec"]))
            self.assertIn("-Pdayforge.deviceTestScope=k60-full", receipt["command"])
            log = self.gate.run / f"shard-{index}-utp-popup.log"
            self.assertEqual(digest(log), receipt["installed_sample"]["popup_observation_sha256"])
            self.assertIn(shards.PREFIX + "notClass=" + shards.C25, receipt["command"])
            count = len(self.gate.calls)
            self.assertEqual(receipt, self.run_one(index, ordinary))
            self.assertEqual(count, len(self.gate.calls))
        self.assertEqual(112500, shards.session_seconds(serial))
        self.assertEqual(167100, shards.session_seconds("one-phone"))
        self.gate.serial = "one-phone"
        with self.assertRaisesRegex(ValueError, "Incompatible persisted"):
            self.run_one(0, ordinary)

    def test_disconnected_xml_retains_observed_identity_and_missing_ec_for_later_reconciliation(
        self,
    ):
        ordinary = self.discover()
        receipt = self.run_one(0, ordinary, "disconnected")
        self.assertEqual("incomplete", receipt["status"])
        self.assertEqual([["com.dayforge.Test0", "a"]], receipt["actual"])
        self.assertEqual([["com.dayforge.Test0", "b"]], receipt["missing"])
        self.assertEqual({}, receipt["coverage_sha256"])
        self.assertEqual("passed", self.run_one(1, ordinary)["status"])

    def test_no_sampling_on_starting_line_alone_and_actual_wrong_installed_image_is_red(
        self,
    ):
        ordinary = self.discover()
        one = self.run_one(0, ordinary, "never_started")
        self.assertEqual("incomplete", one["status"])
        self.assertFalse((self.gate.run / "shard-0-active-before.log").exists())
        self.gate.bad_hash = True
        two = self.run_one(1, ordinary)
        self.assertEqual("incomplete", two["status"])
        self.assertIn("Installed image mismatch", two["installed_sample"]["error"])

    def test_no_reexecution_of_started_shard_and_no_extra_class_filter(self):
        ordinary = self.discover()
        with self.assertRaisesRegex(ValueError, "Unexpected joint"):
            shards.run_ordinary_shard(
                self.gate, 0, ordinary, self.hashes, [shards.PREFIX + "class=Other"]
            )
        (self.gate.run / "shard-0-started.json").write_text("{}")
        with self.assertRaises(FileExistsError):
            self.run_one(0, ordinary)
        self.assertFalse((self.gate.run / "shard-0.log").exists())

    def test_crash_is_reported_even_if_agp_emitted_every_xml_row_and_ec(self):
        ordinary = self.discover()
        receipt = self.run_one(0, ordinary, "runner_crash")
        self.assertEqual("incomplete", receipt["status"])
        self.assertFalse(receipt["missing"])
        self.assertTrue(
            any("crashed instrumentation" in issue for issue in receipt["issues"])
        )
