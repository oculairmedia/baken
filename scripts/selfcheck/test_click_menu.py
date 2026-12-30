import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock

from virtual_pointer import receive

from click_menu import verdict


class ClickMenuTest(unittest.TestCase):
    def test_no_composer_is_environment(self):
        self.assertTrue(verdict('', '', '').startswith('environment:'))

    def test_invisible_sheet_fails(self):
        self.assertEqual(verdict('message', 'message', 'message'), 'fail: add menu invisible')

    def test_open_and_dismiss(self):
        menu = 'add to message attach image open canvas'
        self.assertEqual(verdict('message', menu, 'message'), 'pass')
        self.assertTrue(verdict('message', menu, menu).startswith('fail:'))

    def test_partial_ocr(self):
        for label in ('attach image', 'open canvas'):
            self.assertTrue(verdict('message ' + label, label, 'message').startswith('environment:'))
            self.assertTrue(verdict('message', label, 'message ' + label).startswith('fail:'))
            self.assertEqual(verdict('message', label, 'message'), 'pass')

    def test_split_header_and_eof(self):
        sock = Mock()
        sock.recv.side_effect = [b'abc', b'defgh', b'abc', b'']
        self.assertEqual(receive(sock, 8), b'abcdefgh')
        with self.assertRaises(OSError):
            receive(sock, 8)


class LauncherTest(unittest.TestCase):
    """The real launcher with stand-ins for sway, the app and the click script."""

    def launch(self, app, clicks):
        script = Path(__file__).parents[1] / 'desktop' / 'wayland-click.sh'
        with tempfile.TemporaryDirectory() as tmp:
            stubs = {
                'sway': '#!' + sys.executable + "\nimport os, socket, time\ns = socket.socket(socket.AF_UNIX)\n"
                        "s.bind(os.environ['XDG_RUNTIME_DIR'] + '/wayland-1')\ntime.sleep(60)\n",
                'app': '#!/bin/bash\n' + app + '\n',
                'python3': '#!/bin/bash\nsleep 1\nexit ' + str(clicks) + '\n',
            }
            for name, text in stubs.items():
                Path(tmp, name).write_text(text)
                Path(tmp, name).chmod(0o755)
            env = dict(os.environ, PATH=tmp + ':' + os.environ['PATH'])
            return subprocess.run(['bash', str(script), tmp + '/app', tmp + '/out'],
                                  env=env, capture_output=True, text=True, timeout=30)

    def test_ended_app_is_a_fault_of_the_app(self):
        result = self.launch('exit 3', 2)
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn('the app ended', result.stdout)

    def test_living_app_keeps_the_verdict(self):
        for verdict_code in (0, 1, 2):
            self.assertEqual(self.launch('exec sleep 30', verdict_code).returncode, verdict_code)


class PackageTest(unittest.TestCase):
    """The step around the launcher, with the folder names the packager really uses."""

    def click(self, folder, count=1, verdict_code=0, unpack='mkdir squashfs-root && touch squashfs-root/AppRun', says='echo clicked'):
        script = Path(__file__).parents[1] / 'desktop' / 'click-package.sh'
        with tempfile.TemporaryDirectory() as tmp:
            packages = Path(tmp, 'main', folder)
            packages.mkdir(parents=True)
            Path(tmp, 'main', 'graalvm-app').mkdir(exist_ok=True)
            for index in range(count):
                Path(packages, f'baken-{index}.AppImage').write_text('#!/bin/bash\n' + unpack + '\n')
            stub = Path(tmp, 'dbus-run-session')
            stub.write_text(f'#!/bin/bash\ntest -e "$4" || exit 9\n{says}\nexit {verdict_code}\n')
            stub.chmod(0o755)
            env = dict(os.environ, PATH=tmp + ':' + os.environ['PATH'])
            result = subprocess.run(['bash', str(script), tmp + '/main', tmp + '/out'], env=env, capture_output=True, text=True, timeout=30)
            return result.returncode, Path(tmp, 'out', 'verdict.txt').read_text()

    def test_the_packagers_folder_name(self):
        self.assertEqual(self.click('graalvm-AppImage'), (0, 'clicked\n'))

    def test_the_verdict_is_passed_on(self):
        for verdict_code in (1, 2):
            self.assertEqual(self.click('graalvm-AppImage', verdict_code=verdict_code)[0], verdict_code)

    def test_no_or_several_packages_fail_with_a_reason(self):
        for count in (0, 2):
            code, verdict_text = self.click('graalvm-AppImage', count)
            self.assertEqual(code, 1)
            self.assertIn(f'found {count}', verdict_text)

    def test_every_early_stop_leaves_a_verdict(self):
        self.assertEqual(self.click('graalvm-AppImage', unpack='exit 7'),
                         (7, 'fail: stopped while unpacking the package (exit 7)\n'))
        self.assertEqual(self.click('graalvm-AppImage', verdict_code=5, says=':'),
                         (5, 'fail: stopped while starting the click check (exit 5)\n'))
