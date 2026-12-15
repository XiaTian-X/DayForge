"""Pure host checks of the approved JUnit evidence and its two-phone admission."""
from pathlib import Path
from tempfile import TemporaryDirectory
import json
import unittest
from unittest.mock import patch

from tools import joint_method_timeouts as J
from tools import run_dual_physical_acceptance as D


class JointTimeoutTest(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(TemporaryDirectory())).resolve()
        self.source = self.root / J.SOURCE
        self.source.parent.mkdir(parents=True)
        self.policy = J.METHOD_TIMEOUTS.copy()
        self.legacy = dict.fromkeys(self.policy, J.DEFAULT_MS)

    def source_policy(self, methods):
        self.source.write_text("\n".join(f"@Test(timeout = {v}) fun {k}() {{}}" for k, v in methods.items()))

    def dump(self, owner, methods):
        lines = [b"Class #7 annotations:"]
        for i, (name, timeout) in enumerate(methods.items()):
            lines.append(f"Annotations on method #{i} '{name}'".encode())
            lines.append(b"  VISIBILITY_RUNTIME Lorg/junit/Test;" +
                         (f" timeout={timeout}".encode() if timeout else b""))
        return lines + [b"Class #7            -", b"  Class descriptor  : '" + owner + b"'"]

    def test_only_three_named_exceptions_exist_in_current_checkout(self):
        actual = J.frozen_source_timeouts(Path(__file__).resolve().parents[2])
        self.assertEqual({"realForwardTimerContinuesAcrossActualSync", "realCountdownTimerContinuesAcrossActualSync",
                          "realMixedCoreFactsKeepGoalMetricLinksAndBothCountModes"}, {k for k, v in actual.items() if v == 180000})
        self.assertEqual(2, sum(v == 150000 for v in actual.values()))
        for changed in (self.policy | {"newMethod": 180000}, dict.fromkeys(self.policy, 180000)):
            self.source_policy(changed)
            with self.assertRaises(ValueError):
                J.frozen_source_timeouts(self.root)
        self.source_policy(self.legacy)
        self.assertEqual(self.legacy, J.frozen_source_timeouts(self.root))

    def test_default_and_explicit_runtime_annotations_belong_to_the_exact_dex_class(self):
        mixed = {k: v if v != J.DEFAULT_MS else None for k, v in self.policy.items()}
        lines = self.dump(b"Lunrelated/Class;", {"foreign": 150000}) + self.dump(J.DESCRIPTOR, mixed)
        self.assertEqual([self.policy], list(J.annotations_from_dump(lines)))
        for wrong in (b"  VISIBILITY_RUNTIME Lorg/junit/Test; timeout=180000 other=1",
                      b"  VISIBILITY_RUNTIME Lorg/junit/Test; timeout=n/a"):
            malformed = [wrong if b"timeout=180000" in entry else entry for entry in lines]
            with self.assertRaises(ValueError):
                list(J.annotations_from_dump(malformed))

    def test_evidence_requires_native_budget_and_each_role_to_match_the_new_apk(self):
        self.source_policy(self.policy)
        app = self.root / "test.apk"
        app.write_bytes(b"isolated archive fixture")
        for name in ("tools/joint_method_timeouts.py", "tools/run_android_tests.py"):
            path = self.root / name
            path.parent.mkdir(exist_ok=True)
            path.write_text("fixture")
        source = self.root / "files.json"
        source.write_text(json.dumps({"files": {name: D.sha(self.root / name) for name in
            (J.SOURCE, "tools/joint_method_timeouts.py", "tools/run_android_tests.py")}}))
        admission = {"artifacts": {D.TEST: [{"path": app.name, "sha256": D.sha(app)}]},
                     "q04a_sources": {"path": source.name, "sha256": D.sha(source)}}
        field = "joint_method_timeouts_ms"
        record = {field: self.policy}
        native = self.root / "native"
        native.mkdir()
        archive = self.root / "archive"
        archive.mkdir()
        budget = {"selected_classes": [D.JOINT_CLASS], "case_timeout_msec": J.DEFAULT_MS, field: self.policy}
        for base in (native, archive):
            (base / "targeted-budget.json").write_text(json.dumps(budget))
        leaves = {"targeted-budget.json": D.sha(native / "targeted-budget.json")}

        def verify(pre=record, result=record, review=record):
            D.validate_joint_timeouts(self.root, native, pre, result, review, leaves, archive, admission)

        with patch.object(J, "apk_timeouts", return_value=self.policy) as apk:
            verify()
            apk.assert_called_once_with(app, self.policy)
            for missing_from in range(3):
                inputs = [record, record, record]
                inputs[missing_from] = {}
                with self.assertRaises(D.P.Failed):
                    verify(*inputs)
            with self.assertRaises(D.P.Failed):
                verify({field: self.legacy})
            (native / "targeted-budget.json").write_text(json.dumps(budget | {"case_timeout_msec": 180000}))
            with self.assertRaises(D.P.Failed):
                verify()
            self.source_policy(self.legacy)
            verify({}, {}, {})
            apk.assert_called_with(app, self.legacy)
