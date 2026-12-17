"""Desktop packaging regression tests: contracts."""
import re
import unittest

from desktop_packaging_fixtures import LinuxPackageFixtures, REPO


class DesktopPackagingContractTests(LinuxPackageFixtures, unittest.TestCase):
    def test_release_declares_native_hotkey_build_prerequisites(self):
        release = (REPO / '.github/workflows/release.yml').read_text()
        setup = release.split('name: Install Linux packaging and X11 smoke dependencies', 1)[1].split('\n      - name:', 1)[0]
        for dependency in ['gcc', 'pkg-config', 'patch', 'libx11-dev', 'libglib2.0-dev']:
            self.assertIn(dependency, setup)


    def test_hotkey_arguments_are_lazy_and_task_filters_do_not_realize_tasks(self):
        build = (REPO / 'android-compose/desktop/build.gradle.kts').read_text()
        hotkey = build.split('tasks.register<Exec>("buildDesktopLinuxHotkey")', 1)[1].split('} else {', 1)[0]
        self.assertIn('objects.newInstance<DesktopHotkeyArguments>()', hotkey)
        self.assertIn('argumentProviders.add(hotkeyArguments)', hotkey)
        self.assertNotIn('CommandLineArgumentProvider {\n            listOf(', hotkey)
        self.assertNotIn('doFirst', hotkey)
        self.assertNotIn('tasks.matching', build)
        self.assertIn('inputs.files(upstreamHotkey', hotkey)
        self.assertIn('builtBy(checkNotNull(buildDesktopLinuxHotkey))', build)


    def test_other_platform_libopus_builds_stay_out_of_the_merged_jar(self):
        # letta-mobile-3w20c: kopus-jvm is a universal jar (five ~5 MB, barely compressible libopus_jni builds).
        # Keeping all five pushed the Windows installers 20 MB over the 360 MB ceiling; the loader only opens the
        # entry for its own os.name/os.arch, so flattenJars keeps the host's build and drops the rest.
        build = (REPO / 'android-compose/desktop/build.gradle.kts').read_text()
        flatten = build.split('AbstractJarsFlattenTask::class.java', 1)[1].split('\ntasks.configureEach', 1)[0]
        self.assertIn('trimOpusNatives && anyOpusNative.matches(it.name) && it.name != hostOpusNative', flatten)
        # The host's own build is required, so a kopus layout change fails packaging instead of shipping no codec.
        self.assertIn('check(!trimOpusNatives || zip.getEntry(hostOpusNative) != null)', flatten)
        self.assertIn('"native/windows/x86_64/libopus_jni.dll" else "native/linux/x86_64/libopus_jni.so"', flatten)
        pattern = re.search(r'val anyOpusNative = Regex\("(.+)"\)', build).group(1).replace('\\\\', '\\')
        entry = re.compile(pattern)
        kopus_entries = ['native/windows/x86_64/libopus_jni.dll', 'native/linux/x86_64/libopus_jni.so',
                         'native/linux/arm64/libopus_jni.so', 'native/macos/x86_64/libopus_jni.dylib',
                         'native/macos/arm64/libopus_jni.dylib']
        for name in kopus_entries:
            self.assertTrue(entry.fullmatch(name), name)
        # Other native libraries and the classes that load libopus are never matched.
        for name in ['eu/buney/kopus/OpusLoader.class', 'native/x86_64-pc-windows-gnu/automerge_jni.dll',
                     'win32-x86-64/iroh_ffi.dll', 'libletta_mermaid_renderer.so']:
            self.assertFalse(entry.fullmatch(name), name)


    def test_uber_jar_task_enables_zip64(self):
        # letta-mobile-u4u8q: the merged runtime classpath exceeds 65535 entries, so the Nucleus Jar task that
        # re-packs flattened.jar fails with "Archive contains more than 65535 entries" unless zip64 is on.
        build = (REPO / 'android-compose/desktop/build.gradle.kts').read_text()
        block = build.split('tasks.withType(org.gradle.jvm.tasks.Jar::class.java).configureEach {', 1)[1].split('\n}\n', 1)[0]
        self.assertIn('if (name == "packageUberJarForCurrentOS") isZip64 = true', block)
        # Never realize tasks eagerly: the plugin registers the Jar lazily after this script body runs.
        self.assertNotIn('tasks.named("packageUberJarForCurrentOS")', build)
        self.assertNotIn('tasks.matching', build)


    def test_host_mapping_and_existing_windows_contract_are_retained(self):
        build = (REPO / 'android-compose/desktop/build.gradle.kts').read_text()
        for expected in ['if (isWindowsHost) "win-x64" else "linux-x64"',
                         'if (isWindowsHost) "windows-x64" else "linux-x64"',
                         'if (isWindowsHost) "zip" else "tar.gz"',
                         'TargetFormat.Exe, TargetFormat.Msi', 'TargetFormat.AppImage',
                         'val desktopNodeVersion = "24.22.1"',
                         'd2046d28c2c3dcd211ac5145c0bf30e2047ef9dfb306693c8c6e2eccd8b95fa5',
                         'eb6728e77c576a35162c122c45ccadf224d89ff00abc8dae46cc2897c6002d7c',
                         '22e09469aaef1190d4320e0621ea35f7e944a872c38b7c485f817672cbe25461ffb82db151e93d413c1889cf42bc486041e54e10c30a2601aa8170ef19e4ed98',
                         '44e25263-67d4-443c-b85c-655a41118add',
                         'it.dir("$desktopRuntimePlatform/letta-code-runtime")']:
            self.assertIn(expected, build)
        release = (REPO / '.github/workflows/release.yml').read_text()
        for asset in ['release-assets/exe/*.exe', 'release-assets/msi/*.msi', 'release-assets/*.yml',
                      'release-assets/*.tar', 'release-assets/*.AppImage', 'release-assets/*.AppImage.sha256']:
            self.assertIn(asset, release)
        self.assertIn('needs: [android-apk, desktop-native, desktop-installers, linux-desktop, server-wrapper]', release)
        # The native installers are the release build and the only update targets; the JVM ones are the -jvm fallback.
        for asset in ['release-assets/native/*.exe', 'release-assets/native/*.msi', 'release-assets/native/*.AppImage']:
            self.assertIn(asset, release)
        self.assertIn('uses: ./.github/workflows/desktop-graalvm.yml', release)
        self.assertIn(
            'python3 scripts/desktop/stage-update-feed.py release-assets/native update-input "$RELEASE_TAG"',
            release,
        )
        self.assertIn('Generate Nucleus Windows and Linux update metadata', release)
        self.assertIn('artifacts-path: update-input', release)
        self.assertIn('"$UPDATE_YML_PATH/$CHANNEL.yml" "$UPDATE_YML_PATH/$CHANNEL-linux.yml" release-assets/', release)
        self.assertIn('release-assets/native/*.exe.blockmap', release)
        self.assertIn("$_.BaseName + '-jvm' + $_.Extension", release)
        self.assertIn('baken-${ARTIFACT_TAG}-linux-x64-jvm.AppImage', release)

        native = (REPO / '.github/workflows/desktop-graalvm.yml').read_text()
        self.assertIn('$blockmap = "$($installer.FullName).blockmap"', native)
        self.assertIn('Copy-Item -LiteralPath $blockmap -Destination $out', native)
        self.assertIn('dbus-run-session -- bash ../scripts/desktop/linux-package-smoke.sh', release)


    def test_windows_smoke_retains_native_window_diagnostics(self):
        workflow = (REPO / '.github/workflows/desktop.yml').read_text()
        smoke = workflow.split('      - name: Smoke the packaged Windows app', 1)[1].split('\n      - name:', 1)[0]
        script = (REPO / 'scripts/desktop/windows-package-smoke.ps1').read_text()
        self.assertIn('windows-package-smoke.ps1', smoke)
        self.assertIn('GetWindowThreadProcessId', script)
        self.assertIn('IsWindowVisible', script)
        self.assertIn('GetWindow(hwnd, 4)', script)
        self.assertIn("Write-WindowSnapshot 'before-cleanup'", script)
        self.assertIn("'desktop.png'", script)
        self.assertIn('Get-EligibleFrame $App.Id $ImagePath $LauncherPath', script)
        self.assertIn('Confirm-StableFrame $frame', script)
        # Nucleus 3's tao runtime owns the app frame; AWT frames are gone.
        self.assertIn("$AppFrameClass = 'Window Class'", script)
        self.assertIn('$Window.Class -ne $AppFrameClass', script)
        self.assertNotIn("'SunAwtFrame'", script)
        self.assertIn('Test-PackagedChild $process $imagePrefix', script)
        self.assertIn('Stopwatch]::StartNew()', script)
        self.assertNotIn('if ($app.MainWindowHandle -ne 0)', script)
        self.assertNotIn('MainWindowTitle -match', script)


    def test_windows_smoke_isolates_before_first_bundled_probe(self):
        smoke = (REPO / 'scripts/desktop/windows-package-smoke.ps1').read_text()
        before_probes = smoke.split('$version = & $node --version', 1)[0]
        for key in ['HOME', 'USERPROFILE', 'LETTA_HOME', 'APPDATA', 'LOCALAPPDATA', 'XDG_CONFIG_HOME', 'XDG_CACHE_HOME',
                    'XDG_DATA_HOME', 'XDG_STATE_HOME', 'XDG_RUNTIME_DIR', 'JAVA_TOOL_OPTIONS']:
            self.assertIn(f'$env:{key} = ', before_probes, key)


    def test_native_build_is_smoked_until_window_and_iroh_are_up(self):
        workflow = (REPO / '.github/workflows/desktop-graalvm.yml').read_text()
        self.assertIn('scripts/desktop/native-smoke.ps1', workflow)
        self.assertIn('scripts/desktop/native-smoke.sh', workflow)
        self.assertNotIn('allowMissingRiveBridge', workflow)
        windows = (REPO / 'scripts/desktop/native-smoke.ps1').read_text()
        linux = (REPO / 'scripts/desktop/native-smoke.sh').read_text()
        for script in [windows, linux]:
            self.assertIn('-Dletta.desktop.readyFile=', script)
        self.assertIn('MainWindowHandle -ne 0', windows)
        self.assertIn('xdotool search --onlyvisible --pid', linux)
        desktop = (REPO / '.github/workflows/desktop.yml').read_text()
        self.assertIn('needs: [native, windows-installer, linux-desktop]', desktop)


if __name__ == '__main__':
    unittest.main(verbosity=2)
