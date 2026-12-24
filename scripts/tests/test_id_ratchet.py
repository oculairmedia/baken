"""The quick id ratchet counts like IdRatchetScan.kt and compares with the committed baselines."""

import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "ci"))
import id_ratchet  # noqa: E402


class IdRatchetTest(unittest.TestCase):
    def test_counts_parameters_but_not_properties(self):
        cases = {
            "fun stop(requestId: String, turnID: String?) = Unit": 2,
            "val requestId: String = value": 0,
            "val Frame.requestId: String get() = id": 0,
            "class Stop(val requestId: String, runId: String)": 1,
            "fun stop(requestId: RequestId, id: String, name: String)": 0,
            "fun stop(requestIds: List<String>, valueId: StringBuilder)": 0,
        }
        for line, expected in cases.items():
            with self.subTest(line):
                self.assertEqual(expected, id_ratchet.raw_id_parameters(line))

    def test_counts_id_literals(self):
        cases = {
            'val id = "agent-$name"': 1,
            'testTag("agent-row")': 0,
            'if (conversationId == "default") "cm-x"': 2,
            'theme = "default"': 0,
        }
        for line, expected in cases.items():
            with self.subTest(line):
                self.assertEqual(expected, id_ratchet.id_literals(line))

    def test_repository_matches_its_baselines(self):
        self.assertEqual([], id_ratchet.problems(id_ratchet.COMPOSE))

    def test_a_new_raw_parameter_and_a_stale_literal_line_fail(self):
        with tempfile.TemporaryDirectory() as folder:
            compose = Path(folder)
            source = compose / "sharedLogic/src/commonMain/kotlin"
            source.mkdir(parents=True)
            (compose / "sharedLogic/build.gradle.kts").touch()
            (source / "Stop.kt").write_text("// fun old(runId: String)\nfun stop(runId: String) = Unit\n")
            ignored = compose / "sharedLogic/src/commonTest/kotlin"
            ignored.mkdir(parents=True)
            (ignored / "StopTest.kt").write_text("fun stop(runId: String) = Unit\n")
            tests = compose / "architecture-tests"
            tests.mkdir()
            (tests / "raw-id-params-baseline.txt").write_text("# none\n")
            (tests / "id-literal-baseline.txt").write_text("sharedLogic/src/commonMain/kotlin/Stop.kt 1\n")
            report = id_ratchet.problems(compose)
            self.assertEqual(2, len(report))
            self.assertIn("1 String id parameters, 0 allowed", report[0])
            self.assertIn("lower its id-literal-baseline.txt line", report[1])


if __name__ == "__main__":
    unittest.main()
