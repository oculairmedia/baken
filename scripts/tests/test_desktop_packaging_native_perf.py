"""Desktop packaging regression tests for the native performance harness."""
import argparse
import importlib.util
import json
import os
import pathlib
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

from desktop_packaging_fixtures import REPO

spec = importlib.util.spec_from_file_location("native_perf", REPO / "scripts/desktop/native-perf.py")
native_perf = importlib.util.module_from_spec(spec)
with patch.dict(sys.modules, {"psutil": Mock(), spec.name: native_perf}):
    spec.loader.exec_module(native_perf)
native_perf.psutil.Process.return_value.create_time.return_value = 0.0


pages_spec = importlib.util.spec_from_file_location("pages", REPO / "scripts/desktop/route_walk_pages.py")
pages = importlib.util.module_from_spec(pages_spec)
pages_spec.loader.exec_module(pages)


class PageTests(unittest.TestCase):
    def test_interpolates_cpu_at_dwell_edges(self):
        data = dict(start_ms=50, end_ms=3050, samples=[[0, 0], [1500, 1500], [1600, 1700], [3100, 1700]])
        costs, drift = pages.page_costs(data, ["Home", "Chat"])
        self.assertEqual({"Home": 1550, "Chat": 100}, costs)
        self.assertEqual(0, drift)

    def test_marks_only_strict_separation(self):
        a = [1, 2, 3, 4]
        self.assertNotIn("*", pages.row("Home", a, [4, 5, 6, 7]))
        self.assertIn("*", pages.row("Home", [5, 6, 7, 8], a))


class NativePerfTests(unittest.TestCase):
    @staticmethod
    def launch(evidence, extra=()):
        return native_perf.PerfLaunch(evidence / "app", evidence, 1, list(extra), evidence / "home")

    def test_timeline_tracks_report_edges_and_process_cpu(self):
        with tempfile.TemporaryDirectory() as root:
            launch = self.launch(pathlib.Path(root))
            proc = Mock()
            proc.cpu_times.return_value = argparse.Namespace(user=1, system=0.25)
            native_perf.Timeline(launch).observe(proc, ["begin route-walk"])
            proc.cpu_times.assert_not_called()
            timeline = native_perf.Timeline(native_perf.replace(launch, cpu_timeline=True))
            with patch.object(native_perf.time, "monotonic", side_effect=[1, 1.1, 1.2]):
                timeline.observe(proc, [])
                timeline.observe(proc, ["begin route-walk"])
                timeline.observe(proc, ["frames route-walk count=20"])
            data = json.loads((launch.evidence / "cpu-timeline.json").read_text())
            self.assertEqual([1100, 1250], data["samples"][1])
            self.assertEqual((1050, 1150), (data["start_ms"], data["end_ms"]))

    def test_done_report_requires_clean_process_exit(self):
        for code in (0, 7):
            with self.subTest(code=code), tempfile.TemporaryDirectory() as tmp:
                evidence = pathlib.Path(tmp)
                process = Mock()
                process.wait.return_value = code
                process.poll.return_value = code

                def launch(*_args, **_kwargs):
                    (evidence / "perf-report.txt").write_text("done\n", encoding="utf-8")
                    return process

                with patch.object(native_perf.subprocess, "Popen", side_effect=launch):
                    launch = self.launch(evidence)
                    if code:
                        with self.assertRaisesRegex(RuntimeError, "exited with code 7 after"):
                            native_perf.run_once(launch)
                    else:
                        self.assertEqual({}, native_perf.run_once(launch)["frames"])

    def test_reference_ratio_is_paired_per_run_before_best_of(self):
        runs = [
            {"frames.route-walk.cpu_ms": 10000, "reference.cpu_ms": 2000},
            {"frames.route-walk.cpu_ms": 12000, "reference.cpu_ms": 3000},
        ]
        measured = native_perf.best_of_normalized(runs)
        self.assertEqual(4, measured["frames.route-walk.cpu_reference_ratio"])
        self.assertEqual(10000, measured["frames.route-walk.cpu_ms"])

    def test_core_identity_alternates_launch_order_and_keeps_samples_by_mode(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            exe = root / "app"
            exe.touch()
            (root / "libbaken_core.so").touch()
            options = argparse.Namespace(evidence=root, platform="linux", runs=2, timeout=1, extra=[])
            samples = [
                {"first_frame_ms": 40, "settled_rss_mib": 12},
                {"first_frame_ms": 35, "settled_rss_mib": 14, "library_load_ms": 5},
                {"first_frame_ms": 45, "settled_rss_mib": 16, "library_load_ms": 7},
                {"first_frame_ms": 30, "settled_rss_mib": 10},
            ]
            with (
                patch.object(native_perf, "measure_core_identity_launch", side_effect=samples) as measure,
                patch.object(native_perf, "check_core_identity_restarts") as restart,
                patch.object(native_perf, "print_core_identity_summary"),
                patch("builtins.print") as output,
            ):
                self.assertEqual(0, native_perf.report_core_identity_ab(options, exe))
            self.assertEqual(["off", "identity", "identity", "off"], [call.args[1] for call in measure.call_args_list])
            self.assertEqual(root / "core-identity-1" / "home", restart.call_args.args[0].home)
            report = json.loads((root / "core-identity-ab.json").read_text(encoding="utf-8"))
            self.assertEqual([samples[0], samples[3]], report["samples"]["off"])
            self.assertEqual(samples[1:3], report["samples"]["identity"])
            self.assertEqual(5, report["on_minus_off"]["first_frame_ms"])
            self.assertEqual(6, report["library_load_ms"])
            for mode, runs in report["samples"].items():
                for index, sample in enumerate(runs, 1):
                    output.assert_any_call(f"Core identity {mode} sample {index}: {json.dumps(sample, sort_keys=True)}")

    def test_default_launch_clears_opt_in_and_rejects_any_core_store(self):
        with tempfile.TemporaryDirectory() as tmp:
            evidence = pathlib.Path(tmp)
            (evidence / "stdout.log").write_text("", encoding="utf-8")
            launch = self.launch(evidence, ["-Dbaken.coreNode=identity", "-Dother=1"])
            metrics = {"ttff_ms": 1, "memory": {"start": {"ws_mb": 2}}}
            with patch.dict(os.environ, {"BAKEN_CORE_NODE": "identity"}), patch.object(
                native_perf, "run_once", return_value=metrics
            ) as run:
                native_perf.measure_core_identity_launch(launch, "off")
                self.assertEqual(["-Dother=1"], run.call_args.args[0].extra)
                self.assertNotIn("BAKEN_CORE_NODE", run.call_args.args[0].env)
                (evidence / "home" / ".baken" / "core-node").mkdir(parents=True)
                with self.assertRaisesRegex(RuntimeError, "default launch created"):
                    native_perf.measure_core_identity_launch(launch, "off")

    def test_opt_in_must_reach_running_node_probe(self):
        with tempfile.TemporaryDirectory() as tmp:
            evidence = pathlib.Path(tmp)
            (evidence / "stdout.log").write_text("", encoding="utf-8")
            launch = self.launch(evidence)
            with patch.object(native_perf, "run_once") as run:
                with self.assertRaisesRegex(RuntimeError, "unexpected Rust core activation in identity"):
                    native_perf.measure_core_identity_launch(launch, "identity")
                self.assertEqual(["-Dbaken.coreNode=identity"], run.call_args.args[0].extra)

    def test_vault_reset_requires_a_fresh_genesis(self):
        with tempfile.TemporaryDirectory() as tmp:
            evidence = pathlib.Path(tmp)
            state = evidence / "core-identity-1" / "home" / ".baken"
            initial = state / "core-node" / ("0" * 64)
            initial.mkdir(parents=True)
            (initial / "genesis-v1.txt").write_bytes(b"original")
            (initial / "node.sqlite").touch()
            key = state / "iroh-client-identity.enc"
            key.touch()

            with patch.object(native_perf, "measure_core_identity_launch"):
                with self.assertRaisesRegex(RuntimeError, "separate diagnostic constellation"):
                    native_perf.check_core_identity_restarts(native_perf.PerfLaunch(evidence / "app", evidence, 1, [], state.parent))
            self.assertFalse(key.exists())


if __name__ == "__main__":
    unittest.main()
