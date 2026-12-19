"""Static guards for the Windows NSIS step that retires the pre-Baken desktop installs.

The step runs at install time on Windows only, so CI cannot execute it on a PR; these checks pin the
properties a real upgrade test over Baken 0.31.0 showed must hold: the old app is stopped by its real
executable (letta-desktop.exe) before its uninstaller runs, every external wait is bounded so the
installer always exits, and stale shortcuts are found by target, never touching Letta Code or Baken.
"""

import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
WINDOWS = ROOT / 'android-compose/desktop/packaging/windows'
NSH = WINDOWS / 'retire-meridian-desktop.nsh'
PS1 = WINDOWS / 'retire-old-installs.ps1'


def code_lines(text, comment):
    return [line for line in text.splitlines() if line.strip() and not line.strip().startswith(comment)]


class RetireOldInstallsNsisTest(unittest.TestCase):
    def setUp(self):
        self.nsh = NSH.read_text(encoding='utf-8')
        self.nsh_code = '\n'.join(code_lines(self.nsh, ';'))
        self.ps1 = PS1.read_text(encoding='utf-8')

    def test_no_unbounded_wait(self):
        self.assertNotRegex(self.nsh_code, r'\bExecWait\b', 'ExecWait can block the installer forever')
        execs = re.findall(r'nsExec::Exec(?:ToLog|ToStack)?\b[^\n]*', self.nsh_code)
        self.assertTrue(execs)
        for line in execs:
            self.assertIn('/TIMEOUT=', line, f'unbounded external step: {line}')

    def test_old_app_is_stopped_before_its_uninstaller(self):
        stop = self.nsh_code.index('bakenRetirePs Stop')
        uninstall = self.nsh_code.index('!insertmacro bakenRetireInstall')
        self.assertLess(stop, uninstall)
        for exe in ('letta-desktop.exe', 'Letta Desktop.exe', 'Meridian Desktop.exe'):
            self.assertIn(f'bakenTaskkill "{exe}"', self.nsh_code, f'{exe} is not stopped')
            self.assertLess(self.nsh_code.index(f'bakenTaskkill "{exe}"'), uninstall)
        self.assertNotIn('/IM "baken.exe"', self.nsh_code, 'a by-name kill of baken.exe would hit the new install')
        self.assertNotRegex(self.nsh_code, r'taskkill[^\n]*/T\b', 'a tree kill can take the updater-launched installer')

    def test_stop_is_scoped_to_the_old_install_directories(self):
        self.assertIn('Win32_Process', self.ps1)
        self.assertIn('ExecutablePath', self.ps1)
        for name in ("'letta-desktop'", "'meridian-desktop'", "'Baken-native-*'"):
            self.assertIn(name, self.ps1)

    def test_shortcuts_are_removed_by_target_and_never_for_letta_code_or_baken(self):
        self.assertIn('bakenRetirePs Shortcuts', self.nsh_code)
        self.assertIn('$SMPROGRAMS;$DESKTOP', self.nsh_code)
        self.assertIn("-Recurse -File -Filter '*.lnk'", self.ps1)
        self.assertIn('TargetPath', self.ps1)
        self.assertIn("Join-Path $programs 'letta-code'", self.ps1)
        self.assertIn("Join-Path $programs 'baken'", self.ps1)
        # The keep list wins over the old roots.
        test_fn = self.ps1[self.ps1.index('function Test-OldInstallPath'):]
        self.assertLess(test_fn.index('$keep'), test_fn.index('$roots'))

    def test_script_ships_inside_the_installer_and_never_prompts(self):
        self.assertIn('retire-old-installs.ps1', self.nsh_code)
        self.assertRegex(self.nsh_code, r'File "/oname=\$PLUGINSDIR\\retire-old-installs\.ps1"')
        self.assertIn('-NonInteractive', self.nsh_code)
        self.assertIn('exit 0', self.ps1)
        self.assertNotRegex(self.ps1, r'Read-Host|-Confirm\b(?!:\$false)')

    def test_updater_flow_relaunches_baken(self):
        self.assertRegex(self.nsh_code, r'\$\{andIf\} \$\{Silent\}\s*\n\s*\$\{andIf\} \$\{isUpdated\}\s*\n\s*Exec ')

    def test_current_baken_in_instdir_is_stopped_path_scoped_and_relaunched_on_silent_upgrade(self):
        self.assertIn('!macro customInit', self.nsh_code)
        init_macro = self.nsh_code[
            self.nsh_code.index('!macro customInit'):self.nsh_code.index('!macro customInstall')
        ]
        self.assertIn('NUCLEUS_HOT_UPDATE', init_macro)
        self.assertIn('-Action StopCurrent', init_macro)
        self.assertIn('-NewDir "$INSTDIR"', init_macro)
        self.assertIn('-StoppedMarker "$PLUGINSDIR\\baken-stopped.flag"', init_macro)
        self.assertIn('/TIMEOUT=', init_macro)
        self.assertNotIn('/IM "baken.exe"', init_macro)
        self.assertRegex(
            self.nsh_code,
            r'\$\{elseIf\} \$bakenStoppedCurrent == "1"\s*\n\s*\$\{andIf\} \$\{Silent\}\s*\n\s*Exec \'"\$INSTDIR\\\$\{APP_EXECUTABLE_FILENAME\}"\'',
        )
        self.assertIn("'StopCurrent'", self.ps1)
        self.assertIn('function Test-CurrentInstallExecutable', self.ps1)
        self.assertIn('function Stop-CurrentInstallProcesses', self.ps1)
        stop_current = self.ps1[self.ps1.index('function Stop-CurrentInstallProcesses'):]
        self.assertIn('.AddSeconds(15)', stop_current)
        self.assertIn('Set-Content -LiteralPath $stoppedMarker', stop_current)


if __name__ == '__main__':
    unittest.main()
