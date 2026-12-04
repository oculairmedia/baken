import json
import pathlib
import sys
import tempfile
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))

import check_desktop_native_perf as gate  # noqa: E402


class EvaluateTest(unittest.TestCase):
    GATES = {
        "frames.chat-scroll.p95_ms": {"baseline": 20.0, "tolerance_pct": 25, "tolerance_abs": 2},
        "memory.session.private_mb": {"baseline": 400.0, "tolerance_pct": 10, "tolerance_abs": 20},
        "ttff_ms": {"baseline": None, "tolerance_pct": 30, "tolerance_abs": 300},
    }

    def test_within_band_passes(self):
        regressions, improvements, _ = gate.evaluate(
            {"frames.chat-scroll.p95_ms": 24.0, "memory.session.private_mb": 410.0, "ttff_ms": 900}, self.GATES)
        self.assertEqual([], regressions)
        self.assertEqual([], improvements)

    def test_above_ceiling_regresses(self):
        regressions, _, _ = gate.evaluate(
            {"frames.chat-scroll.p95_ms": 26.0, "memory.session.private_mb": 400.0, "ttff_ms": 900}, self.GATES)
        self.assertEqual(1, len(regressions))
        self.assertIn("frames.chat-scroll.p95_ms", regressions[0])

    def test_well_below_asks_for_a_lower_baseline(self):
        _, improvements, _ = gate.evaluate(
            {"frames.chat-scroll.p95_ms": 20.0, "memory.session.private_mb": 300.0, "ttff_ms": 900}, self.GATES)
        self.assertEqual(1, len(improvements))
        self.assertIn("memory.session.private_mb", improvements[0])

    def test_unseeded_is_reported_not_gated(self):
        regressions, _, notes = gate.evaluate(
            {"frames.chat-scroll.p95_ms": 20.0, "memory.session.private_mb": 400.0, "ttff_ms": 99999}, self.GATES)
        self.assertEqual([], regressions)
        self.assertTrue(any("unseeded" in note for note in notes))

    def test_missing_metric_fails(self):
        regressions, _, _ = gate.evaluate({"ttff_ms": 1}, self.GATES)
        self.assertEqual(2, len(regressions))


class MainTest(unittest.TestCase):
    def test_rebaseline_writes_observed_values(self):
        with tempfile.TemporaryDirectory() as tmp:
            baselines = pathlib.Path(tmp, "b.json")
            baselines.write_text(json.dumps({"platforms": {"linux": {"metrics": {
                "ttff_ms": {"baseline": None, "tolerance_pct": 30, "tolerance_abs": 300}}}}}))
            run = pathlib.Path(tmp, "perf.json")
            run.write_text(json.dumps({"platform": "linux", "metrics": {"ttff_ms": 1234.5}}))
            self.assertEqual(0, gate.main([str(run), "--baselines", str(baselines), "--rebaseline"]))
            seeded = json.loads(baselines.read_text())
            self.assertEqual(1234.5, seeded["platforms"]["linux"]["metrics"]["ttff_ms"]["baseline"])
            self.assertEqual(0, gate.main([str(run), "--baselines", str(baselines)]))

    def test_committed_baselines_cover_both_platforms(self):
        data = json.loads(gate.BASELINES_PATH.read_text(encoding="utf-8"))
        self.assertEqual({"windows", "linux"}, set(data["platforms"]))
        self.assertEqual(set(data["platforms"]["windows"]["metrics"]), set(data["platforms"]["linux"]["metrics"]))


if __name__ == "__main__":
    unittest.main()
