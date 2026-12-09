"""Offline contracts for reference tooling. No real capture or HTTP service is needed."""
from contextlib import redirect_stdout
from hashlib import sha256
from io import StringIO
import json
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import Mock, patch

from reference_paths import descendant, run_output
from reference_stt import transcription_check


class CaptureDirectories(unittest.TestCase):
    def test_selected_store_and_manifest_output_can_be_separate(self):
        with TemporaryDirectory() as directory:
            scratch = Path(directory)
            store = scratch / "capture store"
            inputs = store / "inputs"
            (inputs / "nested").mkdir(parents=True)
            (inputs / "history.json").write_text(
                '[{"wav":"nested/fixture.wav","text":"Generated test transcript"}]', encoding="utf-8",
            )
            (inputs / "nested" / "fixture.wav").write_bytes(b"synthetic fixture")
            output = scratch / "manifest output.json"
            script = Path(__file__).with_name("build_manifest.py")
            subprocess.run([sys.executable, str(script), "--store", str(store), "--out", str(output)],
                           check=True, capture_output=True, text=True)
            manifest = json.loads(output.read_text(encoding="utf-8"))
            self.assertEqual(manifest["large_files_store"], str(store))
            entry = manifest["inputs"]["nested/fixture.wav"]
            self.assertEqual(entry["transcript"], "Generated test transcript")
            self.assertEqual(entry["sha256"], sha256(b"synthetic fixture").hexdigest())
            self.assertEqual(manifest["runs"], {})

    def test_run_output_keeps_existing_data_until_replacement(self):
        with TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            target = descendant(root, "trace.json")
            target.write_text("original", encoding="utf-8")
            with run_output(root, "trace.json") as temporary:
                temporary.write_text("replacement", encoding="utf-8")
                self.assertEqual(target.read_text(encoding="utf-8"), "original")
            self.assertEqual(target.read_text(encoding="utf-8"), "replacement")
            with self.assertRaises(RuntimeError):
                with run_output(root, "trace.json") as abandoned:
                    raise RuntimeError("generated output failure")
            self.assertFalse(abandoned.exists())
            self.assertEqual(target.read_text(encoding="utf-8"), "replacement")

    def test_trace_from_generated_pcm_has_confined_outputs(self):
        import trace
        with TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            captured = {
                "run": {"kind": "call8443", "question_wall": {"firstVoiced": 0, "lastVoiced": 1}},
                "renderedSr": 48000, "json": [], "text": [], "wsUrls": [],
                "decodedMeta": [{"t": 10, "rms": 0.5, "n": 4}],
                "renderedMeta": [{"t": 10, "rms": 0.5, "n": 4, "f": 0}],
            }
            (root / "capture.json").write_text(json.dumps(captured), encoding="utf-8")
            for name in ("rendered.s16", "decoded.s16"):
                (root / name).write_bytes(b"\0\0" * 4)
            with patch.object(sys, "argv", ["trace.py", str(root)]), redirect_stdout(StringIO()):
                with patch.object(trace, "transcription_check", return_value={"reply_rendered": "fixture"}) as stt:
                    trace.main()
            report = json.loads((root / "trace.json").read_text(encoding="utf-8"))
            self.assertEqual(report["timeline"]["first_rendered"]["delta_ms"], 9)
            self.assertEqual(report["stt_check"], {"reply_rendered": "fixture"})
            self.assertEqual(stt.call_args.args[1], (root / "reply_rendered.wav").read_bytes())
            self.assertTrue((root / "reply_decoded.wav").is_file())

    def test_an_internal_directory_link_remains_usable(self):
        with TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            child = root / "files"
            child.mkdir()
            try:
                (root / "inputs").symlink_to(child, target_is_directory=True)
            except OSError:
                self.skipTest("directory symlinks unavailable on this host")
            self.assertEqual(descendant(root, "inputs", "fixture.wav"), child / "fixture.wav")


class SttAuthority(unittest.TestCase):
    @patch("reference_stt.http.client.HTTPConnection")
    def test_loopback_observes_operator_port_and_keeps_query_out_of_diagnostics(self, http):
        conn = http.return_value
        conn.getresponse.return_value = Mock(status=200)
        conn.getresponse.return_value.read.return_value = b'{"text":"generated"}'
        result = transcription_check("http://127.0.0.1:8882/audio?token=placeholder", b"generated audio")
        http.assert_called_once_with("127.0.0.1", 8882, timeout=60)
        method, target, body, _headers = conn.request.call_args.args
        self.assertEqual((method, target), ("POST", "/audio?token=placeholder"))
        self.assertIn(b"generated audio", body)
        self.assertEqual(result["engine"], "http://127.0.0.1:8882")
        self.assertEqual(result["reply_rendered"], "generated")
        conn.close.assert_called_once()

    @patch("reference_stt.http.client.HTTPSConnection")
    def test_redirect_status_is_rejected_without_another_request(self, https):
        conn = https.return_value
        conn.getresponse.return_value = Mock(status=307)
        result = transcription_check("https://stt.example.test/audio", b"generated audio")
        self.assertEqual(result["error"], "STT HTTP request failed")
        https.assert_called_once_with("stt.example.test", None, timeout=60)
        conn.request.assert_called_once()
        conn.getresponse.return_value.read.assert_not_called()
        conn.close.assert_called_once()

    @patch("reference_stt.http.client.HTTPConnection")
    @patch("reference_stt.http.client.HTTPSConnection")
    def test_endpoint_policy_refuses_non_http_and_userinfo(self, https, http):
        for url in ("file:///sample.wav", "https://operator:placeholder@stt.example.test/audio",
                    "http://127.0.0.1:not-a-port/audio", "https://stt.example.test:65536/audio",
                    "http://127.0.0.1:0/audio", None):
            with self.subTest(url=url):
                self.assertEqual(transcription_check(url, b"generated audio"),
                                 {"error": "invalid STT HTTP(S) endpoint"})
        https.assert_not_called()
        http.assert_not_called()


if __name__ == "__main__":
    unittest.main()
