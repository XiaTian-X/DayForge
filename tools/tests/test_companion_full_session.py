import hashlib
import json
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest.mock import patch

from tools.run_android_tests import Gate, digest
from tools.run_companion_full import SHARD_SECONDS, check_k60_space, planned_partitions
from tools.tests.test_android_shards import discovery


class CompanionFullSessionTest(unittest.TestCase):
    def test_existing_run_requires_an_actual_isolated_report(self):
        with TemporaryDirectory() as parent:
            repo = Path(parent).resolve()
            first = Gate(repo)
            self.assertEqual(first.run, Gate(repo, existing_run_id=first.run.name).run)
            with self.assertRaises(ValueError):
                Gate(repo, existing_run_id="../unrelated")
            with self.assertRaises(ValueError):
                Gate(repo, existing_run_id="0" * 32)
            linked = first.run.parent / ("1" * 32)
            linked.symlink_to(first.run, target_is_directory=True)
            with self.assertRaises(ValueError):
                Gate(repo, existing_run_id=linked.name)

    def test_budget_and_actual_raw_identity_are_bound_together(self):
        with TemporaryDirectory() as parent:
            repo = Path(parent).resolve()
            original = Gate(repo)
            cases = [["sample.ExampleTest", f"method{i}"] for i in range(3)]
            path = original.run / "identities.json"
            path.write_text(
                json.dumps(
                    {
                        "whole_suite": cases,
                        "shards": {str(i): [c] for i, c in enumerate(cases)},
                    }
                )
            )
            metadata = {
                "scope": "ordinary_log_only_planning",
                "tests_executed": 0,
                "cleanup_completed": True,
                "identities_sha256": digest(path),
            }
            (original.run / "discovery-only.json").write_text(json.dumps(metadata))
            report = {
                "identities_sha256": digest(path),
                "shards": {
                    str(i): {
                        "documented_and_recent": {
                            "seconds_ceil": seconds,
                            "minutes_ceil": seconds // 60,
                        }
                    }
                    for i, seconds in enumerate(SHARD_SECONDS)
                },
            }
            budget = original.run / "shard-planning.json"
            budget.write_text(json.dumps(report))
            self.assertEqual(
                {tuple(x) for x in cases},
                planned_partitions(repo, original.run.name)[0],
            )
            # A faster shard cannot donate its unused minutes to another shard.
            report["shards"]["1"]["documented_and_recent"] = {"seconds_ceil": 61, "minutes_ceil": 2}
            budget.write_text(json.dumps(report))
            self.assertEqual(planned_partitions(repo, original.run.name)[1][1], {tuple(cases[1])})
            cap = SHARD_SECONDS[0]
            for seconds, minutes in (
                (cap + 1, cap // 60 + 1),
                (cap + 1, cap // 60),
                (cap, cap // 60 + 1),
                (61, 1),
                (0, 0),
                (True, 1),
                (1, True),
            ):
                with self.subTest(seconds=seconds, minutes=minutes):
                    report["shards"]["0"]["documented_and_recent"] = {
                        "seconds_ceil": seconds,
                        "minutes_ceil": minutes,
                    }
                    budget.write_text(json.dumps(report))
                    with self.assertRaisesRegex(Exception, "approved shard capacity"):
                        planned_partitions(repo, original.run.name)
            path.write_text(path.read_text() + " ")
            with self.assertRaisesRegex(Exception, "matching physical discovery"):
                planned_partitions(repo, original.run.name)

    def test_k60_planning_rechecks_native_device_logs_and_refuses_another_phone_estimate(self):
        with TemporaryDirectory() as parent:
            gate = Gate(Path(parent).resolve())
            cases = [["sample.ExampleTest", f"method{i}"] for i in range(3)]
            serial = "fixture-k60"
            self.enterContext(patch("tools.companion_full_shards.K60_SERIAL_SHA256",
                                    hashlib.sha256(serial.encode()).hexdigest()))
            path = gate.run / "identities.json"
            path.write_text(json.dumps({"whole_suite": cases, "shards": {str(i): [c] for i, c in enumerate(cases)}}))
            hashes = {}
            for name, members in [("discovery.log", cases), *[(f"partition-{i}.log", [c]) for i, c in enumerate(cases)]]:
                log = gate.run / name
                log.write_text(discovery(members))
                hashes[name] = digest(log)
            meta = {"scope": "ordinary_log_only_planning", "tests_executed": 0, "cleanup_completed": True,
                    "identities_sha256": digest(path), "serial": serial, "model": "23078RKD5C", "api": "36",
                    "log_only": True, "run": gate.run.name, "hashes": hashes, "apk_sha256": ["a" * 64, "b" * 64]}
            (gate.run / "discovery-only.json").write_text(json.dumps(meta))
            forecast = {"seconds_ceil": 61, "minutes_ceil": 2}
            estimates = {"identities_sha256": digest(path), "serial": serial, "apk_sha256": meta["apk_sha256"],
                         "shards": {str(i): {"documented_and_recent": forecast} for i in range(3)}}
            (gate.run / "shard-planning.json").write_text(json.dumps(estimates))
            self.assertEqual({tuple(c) for c in cases}, planned_partitions(gate.repo, gate.run.name, serial)[0])
            estimates["serial"] = "other-fixture"
            (gate.run / "shard-planning.json").write_text(json.dumps(estimates))
            with self.assertRaisesRegex(Exception, "own physical"):
                planned_partitions(gate.repo, gate.run.name, serial)
            estimates["serial"] = serial
            estimates["apk_sha256"] = list(reversed(meta["apk_sha256"]))
            (gate.run / "shard-planning.json").write_text(json.dumps(estimates))
            with self.assertRaisesRegex(Exception, "same APKs"):
                planned_partitions(gate.repo, gate.run.name, serial)
            estimates["apk_sha256"] = meta["apk_sha256"]
            (gate.run / "shard-planning.json").write_text(json.dumps(estimates))
            (gate.run / "partition-0.log").write_text(discovery([cases[1]]))
            with self.assertRaisesRegex(Exception, "Planning discovery log differs"):
                planned_partitions(gate.repo, gate.run.name, serial)

    def test_k60_space_combines_two_cold_profiles_on_one_volume_and_keeps_sealed_worker(self):
        with TemporaryDirectory() as parent:
            repo = Path(parent).resolve()
            gate, worker = Gate(repo / "ordinary"), Gate(repo / "worker")
            gib = 1024**3
            with patch("tools.run_companion_full.shutil.disk_usage", return_value=SimpleNamespace(free=5*gib)):
                with self.assertRaisesRegex(Exception, "Insufficient space"):
                    check_k60_space(gate, worker, False)
            with patch("tools.run_companion_full.shutil.disk_usage", return_value=SimpleNamespace(free=6*gib)):
                check_k60_space(gate, worker, False)
            (worker.run / "c25.json").write_text("{}")
            with patch("tools.run_companion_full.shutil.disk_usage", return_value=SimpleNamespace(free=gib//2)):
                check_k60_space(gate, worker, True)
