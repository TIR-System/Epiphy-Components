"""Exercise policy against real Git trees and JUnit reports in temporary directories."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

import epiphy_gate as gate


class GateTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.addCleanup(os.chdir, os.getcwd())
        os.chdir(temp.name)
        self.env = {k: os.environ.pop(k) for k in list(os.environ) if k.startswith("GIT_")}
        self.addCleanup(os.environ.update, self.env)
        gate.git("init", "-q")
        gate.git("config", "core.hooksPath", ".unused")
        gate.git("config", "user.name", "Fixture")
        gate.git("config", "user.email", "fixture@example.invalid")
        self.path = Path("epiphy-demo/src/main/kotlin/Feature.kt")
        self.path.parent.mkdir(parents=True)
        self.path.write_text("fun run() = 42\n", encoding="utf-8")
        gate.git("add", ".")
        gate.git("-c", "commit.gpgSign=false", "commit", "-qm", "base")
        self.note = dict(actor="Codex / fixture", done="Changed run result",
                         removed="none", remaining="none", evidence="FeatureTest verifies output",
                         review="Public signature unchanged")

    def stage(self, name, text):
        path = Path(name)
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text + "\n", encoding="utf-8")
        gate.git("add", "--", str(path))
        return gate.snapshot()

    def test_reject_unfinished_even_when_worktree_is_cleaned(self):
        pair = self.stage(self.path, 'fun run() = TODO("later")')
        self.path.write_text("fun run() = 7\n", encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "unfinished"):
            gate.policy(*pair)

    def test_test_and_build_regressions(self):
        for name, text in [
            ("epiphy-demo/src/test/Case.kt", "@Disabled"),
            ("epiphy-demo/src/test/Case.kt", "assertEquals(actual, actual)"),
            ("epiphy-demo/src/test/Case.kt", "assertTrue(true)"),
            ("build.gradle.kts", "ignoreFailures = true"),
        ]:
            with self.subTest(text=text):
                pair = self.stage(name, text)
                with self.assertRaises(ValueError):
                    gate.policy(*pair)
                self.stage(name, "// valid")

    def test_documentation_and_comments_are_allowed(self):
        pair = self.stage("docs/example.md", "TODO()")
        gate.validate(self.note, gate.policy(*pair), [])
        gate.policy(*self.stage(self.path, "// TODO(example)"))

    def test_python_fixtures_are_data_but_actual_calls_are_checked(self):
        name = "tools/test_example.py"
        gate.policy(*self.stage(name, 'example = "assertTrue(true)"'))
        for text in ("self.assertTrue(True)", "@unittest.skip('later')\ndef example(): pass"):
            with self.assertRaisesRegex(ValueError, "constant test"):
                gate.policy(*self.stage(name, text))

    def test_removed_test_needs_replacement(self):
        name = "epiphy-demo/src/test/Case.kt"
        self.stage(name, "@Test fun original() = verify()")
        gate.git("-c", "commit.gpgSign=false", "commit", "-qm", "with test")
        with self.assertRaisesRegex(ValueError, "replacement"):
            gate.policy(*self.stage(name, "// deleted"))
        gate.policy(*self.stage(name, "@Test fun replacement() = verifyActualResult()"))

    def test_real_git_hooks_reject_missing_record(self):
        root = Path(gate.__file__).resolve().parent.parent
        shutil.copytree(root / ".githooks", ".githooks")
        for hook in Path(".githooks").iterdir():
            hook.chmod(0o755)
        Path("tools").mkdir()
        shutil.copy(gate.__file__, "tools/epiphy_gate.py")
        gate.git("config", "core.hooksPath", ".githooks")
        self.stage(self.path, "fun run() = 8")
        original = gate.snapshot()
        for extra in ([], ["--no-verify"]):
            result = subprocess.run(["git", "-c", "commit.gpgSign=false", "commit", "-m", "fixture", *extra],
                                    capture_output=True)
            self.assertNotEqual(0, result.returncode)
            self.assertIn(b"Missing current local evidence", result.stderr)
            self.assertEqual(original, gate.snapshot())

    def test_required_fields_deletion_and_stale_evidence(self):
        files = [self.path.as_posix()]
        for field in gate.FIELDS:
            with self.assertRaises(ValueError):
                gate.validate({**self.note, field: "TBD"}, files, [])
        with self.assertRaises(ValueError):
            gate.validate(self.note, files, files)
        with self.assertRaises(ValueError):
            gate.attest(files, self.note, ["EngineeringCharterGuardTest"])
        with self.assertRaises(ValueError):
            gate.attest(files, self.note, ["FeatureTest"])

    def test_junit_requires_real_success(self):
        report = Path("epiphy-demo/build/test-results/test/TEST-Fixture.xml")
        report.parent.mkdir(parents=True)
        report.write_text('<testsuite><testcase classname="a.FeatureTest"><skipped/></testcase>'
                          '<testcase classname="a.NormalTest"/></testsuite>', encoding="utf-8")
        self.assertEqual(["NormalTest"], gate.junit(Path.cwd()))
        report.write_text('<testsuite><testcase><failure/></testcase></testsuite>', encoding="utf-8")
        with self.assertRaises(ValueError):
            gate.junit(Path.cwd())

    def test_hook_verifies_snapshot_and_integrity(self):
        head, tree = self.stage(self.path, "fun run() = 7")
        with self.assertRaisesRegex(ValueError, "Missing"):
            gate.verify()
        data = dict(head=head, tree=tree, files=[self.path.as_posix()], deleted=[],
                    passed=["EngineeringCharterGuardTest", "FeatureTest"], note=self.note)
        gate.archive().mkdir()
        path = gate.archive() / f"{head}-{tree}-{gate.digest(data)}.json"
        path.write_text(json.dumps(data), encoding="utf-8")
        gate.verify()
        path.write_text(json.dumps({**data, "files": []}), encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "changed"):
            gate.verify()
        self.stage(self.path, "fun run() = 8")
        with self.assertRaisesRegex(ValueError, "Missing"):
            gate.verify()


if __name__ == "__main__":
    unittest.main()
