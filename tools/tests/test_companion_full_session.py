import json
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory

from tools.run_android_tests import Gate, digest
from tools.run_companion_full import SHARD_SECONDS, planned_partitions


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
