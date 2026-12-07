"""Release update staging keeps platform installers and NSIS maps paired."""

from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


SCRIPT = Path(__file__).resolve().parents[1] / "desktop" / "stage-update-feed.py"


class DesktopUpdateFeedStagingTest(unittest.TestCase):
    def stage(self, tag: str, *, include_deb: bool = False, include_map: bool = True):
        with tempfile.TemporaryDirectory() as directory:
            native = Path(directory) / "native"
            native.mkdir()
            output = Path(directory) / "update-input"
            assets = [
                "baken-win-x64.exe",
                "baken-win-x64.msi",
                f"baken-{tag}-linux-x64.AppImage",
                f"baken-{tag}-linux-x64.AppImage.sha256",
                "fallback-jvm.exe",
                "fallback-jvm.msi",
                "fallback-jvm.AppImage",
                "unrelated.blockmap",
            ]
            if include_map:
                assets.append("baken-win-x64.exe.blockmap")
            if include_deb:
                assets.append("baken-linux-x64.deb")
            for asset in assets:
                (native / asset).write_text(asset, encoding="utf-8")
            result = subprocess.run(
                [sys.executable, str(SCRIPT), str(native), str(output), tag],
                capture_output=True,
                text=True,
                check=False,
            )
            contents = {
                folder.name: {file.name: file.read_text(encoding="utf-8") for file in folder.iterdir()}
                for folder in output.glob("release-assets-*")
            }
            return result, contents

    def test_stages_native_installer_and_map_names_without_jvm_fallbacks(self):
        result, contents = self.stage("v1.4.0+ci-run")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(["version=1.4.0+ci-run", "channel=latest", "deb_asset="], result.stdout.splitlines())
        windows = {"baken-win-x64.exe", "baken-win-x64.msi", "baken-win-x64.exe.blockmap"}
        self.assertEqual({name: name for name in windows}, contents["release-assets-Windows"])
        appimage = "baken-v1.4.0+ci-run-linux-x64.AppImage"
        self.assertEqual({appimage: appimage}, contents["release-assets-Linux"])

    def test_prereleases_keep_their_channel_and_optional_deb(self):
        for tag, channel in (("v1.5.0-alpha.4", "alpha"), ("v1.5.0-Beta.2", "beta"), ("v1.5.0-rc.2", "beta")):
            with self.subTest(tag=tag):
                result, contents = self.stage(tag, include_deb=True)
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertIn(f"channel={channel}", result.stdout.splitlines())
                self.assertTrue(result.stdout.splitlines()[2].endswith("/native/baken-linux-x64.deb"))
                self.assertIn("baken-linux-x64.deb", contents["release-assets-Linux"])

    def test_missing_sidecar_fails_before_any_manifest_input_is_staged(self):
        result, contents = self.stage("v1.4.0", include_map=False)
        self.assertNotEqual(0, result.returncode)
        self.assertIn("missing or empty NSIS blockmap", result.stderr)
        self.assertFalse(contents)


if __name__ == "__main__":
    unittest.main()
