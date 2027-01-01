import base64
import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock

from virtual_pointer import receive

from click_menu import read_text, verdict


class ClickMenuTest(unittest.TestCase):
    def test_local_chat_fixture(self):
        from click_menu import seed_chat
        with tempfile.TemporaryDirectory() as home:
            root = Path(home) / '.baken'
            seed_chat(Path(home))
            self.assertIn('letta.config.mode=LOCAL', (root / 'desktop-settings.properties').read_text())
            backend = root / 'local-backend'
            chat, = backend.glob('conversations/*/conversation.json')
            record = json.loads(chat.read_text())
            self.assertEqual('Lighthouse', record['summary'])
            def key(value):
                return base64.urlsafe_b64encode(value.encode()).decode().rstrip('=')
            self.assertEqual(key('conversation:' + record['id']), chat.parent.name)
            agent = backend / 'agents' / (key(record['agent_id']) + '.json')
            self.assertEqual(record['agent_id'], json.loads(agent.read_text())['id'])

    def test_provider_setup_is_not_a_composer(self):
        screen = 'How should your agent think? Connect a provider Back'
        self.assertEqual('environment: composer not established', verdict(screen, 'attach image', screen))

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


@unittest.skipUnless(shutil.which('tesseract') and shutil.which('convert'), 'needs tesseract and ImageMagick')
class ReadingTest(unittest.TestCase):
    """Real pictures of the packaged app from GitHub (run 52738886413), where the plain picture lost the menu."""

    def read(self, name):
        return read_text(Path(__file__).with_name('screens').joinpath(name + '.png').read_bytes())

    def test_the_menu_is_read_and_its_absence_still_fails(self):
        before, opened, closed = (self.read(name) for name in ('wide-before', 'wide-menu', 'wide-closed'))
        self.assertEqual(verdict(before, opened, closed), 'pass')
        self.assertEqual(verdict(before, before, closed), 'fail: add menu invisible')
        self.assertTrue(verdict(before, opened, opened).startswith('fail:'))

    def test_the_release_with_the_invisible_menu_fails(self):
        before, opened, closed = (self.read(name) for name in ('wide-before', 'invisible-menu', 'wide-closed'))
        self.assertEqual(verdict(before, opened, closed), 'fail: add menu invisible')


class LauncherTest(unittest.TestCase):
    """The real launcher with stand-ins for sway, the app and the click script."""

    def launch(self, app, clicks):
        script = Path(__file__).parents[1] / 'desktop' / 'wayland-click.sh'
        with tempfile.TemporaryDirectory() as tmp:
            stubs = {
                'sway': '#!' + sys.executable + "\nimport os, socket, time\ns = socket.socket(socket.AF_UNIX)\n"
                        "s.bind(os.environ['XDG_RUNTIME_DIR'] + '/wayland-1')\ntime.sleep(60)\n",
                'app': '#!/bin/bash\n' + app + '\n',
                'python3': '#!/bin/bash\nif [[ $2 == --seed ]]; then exit 0; fi\nsleep 1\nexit ' + str(clicks) + '\n',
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

    UNPACKS = 'mkdir squashfs-root && touch squashfs-root/AppRun'
    CLICKS = 'test -e "$4" || exit 9; echo clicked'

    def run_step(self, packages, check=CLICKS):
        """Every entry of packages is the shell line of one AppImage; check stands in for the click check."""
        script = Path(__file__).parents[1] / 'desktop' / 'click-package.sh'
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp, 'main', 'graalvm-AppImage')
            folder.mkdir(parents=True)
            Path(tmp, 'main', 'graalvm-app').mkdir()
            for index, line in enumerate(packages):
                Path(folder, f'baken-{index}.AppImage').write_text(f'#!/bin/bash\n{line}\n')
            stub = Path(tmp, 'dbus-run-session')
            stub.write_text(f'#!/bin/bash\n{check}\n')
            stub.chmod(0o755)
            env = dict(os.environ, PATH=tmp + ':' + os.environ['PATH'])
            result = subprocess.run(['bash', str(script), tmp + '/main', tmp + '/out'],
                                    env=env, capture_output=True, text=True, timeout=30)
            return result.returncode, Path(tmp, 'out', 'verdict.txt').read_text()

    def test_the_packagers_folder_name(self):
        self.assertEqual(self.run_step([self.UNPACKS]), (0, 'clicked\n'))

    def test_the_verdict_is_passed_on(self):
        for code in (1, 2):
            self.assertEqual(self.run_step([self.UNPACKS], f'{self.CLICKS}; exit {code}'), (code, 'clicked\n'))

    def test_no_or_several_packages_fail_with_a_reason(self):
        for count in (0, 2):
            code, verdict_text = self.run_step([self.UNPACKS] * count)
            self.assertEqual(code, 1)
            self.assertIn(f'found {count}', verdict_text)

    def test_every_early_stop_leaves_a_verdict(self):
        self.assertEqual(self.run_step(['exit 7']),
                         (7, 'fail: stopped while unpacking the package (exit 7)\n'))
        self.assertEqual(self.run_step([self.UNPACKS], 'exit 5'),
                         (5, 'fail: stopped while starting the click check (exit 5)\n'))
