"""Desktop packaging regression tests for the native performance harness."""
import argparse
import importlib.util
import os
import pathlib
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

from desktop_packaging_fixtures import REPO

spec = importlib.util.spec_from_file_location("native_perf", REPO / "scripts/desktop/native-perf.py")
native_perf = importlib.util.module_from_spec(spec)
with patch.dict(sys.modules, {"psutil": Mock()}):
    spec.loader.exec_module(native_perf)
native_perf.psutil.Process.return_value.create_time.return_value = 0.0


class NativePerfTests(unittest.TestCase):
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
                    exe = evidence / "app"
                    if code:
                        with self.assertRaisesRegex(RuntimeError, "exited with code 7 after"):
                            native_perf.run_once(exe, evidence, 1, [])
                    else:
                        self.assertEqual({}, native_perf.run_once(exe, evidence, 1, [])["frames"])

    def test_default_launch_clears_opt_in_and_rejects_any_core_store(self):
        with tempfile.TemporaryDirectory() as tmp:
            evidence = pathlib.Path(tmp)
            (evidence / "stdout.log").write_text("", encoding="utf-8")
            options = argparse.Namespace(extra=["-Dbaken.coreNode=identity", "-Dother=1"], timeout=1)
            metrics = {"ttff_ms": 1, "memory": {"start": {"ws_mb": 2}}}
            with patch.dict(os.environ, {"BAKEN_CORE_NODE": "identity"}), patch.object(
                native_perf, "run_once", return_value=metrics
            ) as run:
                native_perf.measure_core_identity_launch(evidence / "app", evidence, options, "off")
                self.assertEqual(["-Dother=1"], run.call_args.args[3])
                self.assertNotIn("BAKEN_CORE_NODE", run.call_args.kwargs["env"])
                (evidence / "home" / ".letta-mobile" / "core-node").mkdir(parents=True)
                with self.assertRaisesRegex(RuntimeError, "default launch created"):
                    native_perf.measure_core_identity_launch(evidence / "app", evidence, options, "off")

    def test_opt_in_must_reach_running_node_probe(self):
        with tempfile.TemporaryDirectory() as tmp:
            evidence = pathlib.Path(tmp)
            (evidence / "stdout.log").write_text("", encoding="utf-8")
            options = argparse.Namespace(extra=[], timeout=1)
            with patch.object(native_perf, "run_once") as run:
                with self.assertRaisesRegex(RuntimeError, "unexpected Rust core activation in identity"):
                    native_perf.measure_core_identity_launch(evidence / "app", evidence, options, "identity")
                self.assertEqual(["-Dbaken.coreNode=identity"], run.call_args.args[3])

    def test_vault_reset_requires_a_fresh_genesis(self):
        with tempfile.TemporaryDirectory() as tmp:
            evidence = pathlib.Path(tmp)
            state = evidence / "core-identity-1" / "home" / ".letta-mobile"
            initial = state / "core-node" / ("0" * 64)
            initial.mkdir(parents=True)
            (initial / "genesis-v1.txt").write_bytes(b"original")
            (initial / "node.sqlite").touch()
            key = state / "iroh-client-identity.enc"
            key.touch()

            with patch.object(native_perf, "measure_core_identity_launch"):
                with self.assertRaisesRegex(RuntimeError, "separate diagnostic constellation"):
                    native_perf.check_core_identity_restarts(evidence / "app", argparse.Namespace(evidence=evidence))
            self.assertFalse(key.exists())


if __name__ == "__main__":
    unittest.main()
