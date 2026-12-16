#!/usr/bin/env python3
"""Hermetic contract tests for the Stage 2 SSH driver wrapper."""

import os
import pathlib
import subprocess
import tempfile
import unittest

SCRIPT = pathlib.Path(__file__).with_name("move-check-stage2.sh")


class MoveCheckStage2Test(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        root = pathlib.Path(self.temp.name)
        self.a = root / "a-root"
        (self.a / "a").mkdir(parents=True)
        (self.a / "a" / "client.key").write_text("local-key")
        (self.a / "b").mkdir()
        (self.a / "b" / "client.key").write_text("second-local-key")
        self.out = root / "out"
        self.log_a = root / "model-a.jsonl"
        self.log_a.write_text("")
        self.observer = root / "observer"
        self.observer.write_text("#!/bin/sh\n")
        self.bin = root / "bin"
        self.bin.mkdir()
        self.calls = root / "calls"
        self.calls.write_text("")
        (self.bin / "ssh").write_text("#!/bin/sh\nprintf '%s\\n' \"$*\" >> \"$CALLS\"\nexit 0\n")
        (self.bin / "meridian").write_text("#!/bin/sh\nprintf 'cli %s\\n' \"$*\" >> \"$CALLS\"\n")
        for item in self.bin.iterdir():
            item.chmod(0o755)

    def tearDown(self):
        self.temp.cleanup()

    def run_driver(self, **overrides):
        env = os.environ.copy()
        env.update({
            "PATH": f"{self.bin}:{env['PATH']}", "CALLS": str(self.calls),
            "BAKEN_MOVE_CHECK_STAGE2_HOST_B": "graphiti",
            "BAKEN_MOVE_CHECK_STAGE2_ROOT_B": "/tmp/move-check-b123",
            "BAKEN_MOVE_CHECK_ROOT": str(self.a),
            "BAKEN_MOVE_CHECK_A": "baken-peer:v1:node-a@198.51.100.10:443",
            "BAKEN_MOVE_CHECK_B": "baken-peer:v1:node-b@198.51.100.11:443",
            "BAKEN_MOVE_CHECK_TOKEN_A": "token-a", "BAKEN_MOVE_CHECK_TOKEN_B": "token-b",
            "BAKEN_MOVE_CHECK_MODEL_LOG_A": str(self.log_a),
            "BAKEN_MOVE_CHECK_STAGE2_MODEL_LOG_B": "/tmp/move-check-b123/model.jsonl",
            "BAKEN_MOVE_CHECK_OBSERVER": str(self.observer),
            "BAKEN_MOVE_CHECK_OUT": str(self.out), "BAKEN_MOVE_CHECK_CLI": str(self.bin / "meridian"),
        })
        env.update(overrides)
        return subprocess.run(["bash", str(SCRIPT)], env=env, text=True, capture_output=True, check=False)

    def test_runs_batch_ssh_then_the_real_stage_two_driver(self):
        result = self.run_driver()
        self.assertEqual(result.returncode, 0, result.stderr)
        calls = self.calls.read_text()
        self.assertIn("BatchMode=yes", calls)
        self.assertIn("graphiti", calls)
        self.assertIn("cli node move-check --stage 2", calls)

    def test_rejects_unsafe_remote_root_without_ssh(self):
        result = self.run_driver(BAKEN_MOVE_CHECK_STAGE2_ROOT_B="/tmp/move-check-x/../outside")
        self.assertEqual(result.returncode, 64)
        self.assertIn("ROOT_B", result.stderr)
        self.assertEqual("", self.calls.read_text())

    def test_rejects_non_dns_host_without_ssh(self):
        result = self.run_driver(BAKEN_MOVE_CHECK_STAGE2_HOST_B="graphiti;id")
        self.assertEqual(result.returncode, 64)
        self.assertIn("DNS host", result.stderr)
        self.assertEqual("", self.calls.read_text())


if __name__ == "__main__":
    unittest.main()
