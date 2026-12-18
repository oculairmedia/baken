package com.letta.mobile.architecture

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * The W7 sign-off hooks of the on-device runtime (letta-mobile-by4vm.110.7.1 / .110.7.2) are debug-only: a shipping
 * build must have no way to stop the runtime from Settings or to turn the node18-compat trace on. They share the
 * `BuildConfig.DEBUG` constant the other debug Developer entries use (R8 folds it in release), and this test pins
 * the structure that makes that true so a later edit cannot quietly open them up:
 *
 * - the compat trace variable is named in exactly one source file, behind a `debug &&` condition that defaults to
 *   `BuildConfig.DEBUG`; nothing else in the app, in any source set, can put it in the launch environment;
 * - the Stop runtime action is built only by the Developer section's debug entries, handed over only inside the
 *   `if (BuildConfig.DEBUG)` that builds them, and the view model's stop is bound to nothing else.
 */
class OnDeviceRuntimeDebugHooksIsolationTest {
    private val projectRoot: Path = Path.of(requireNotNull(System.getProperty("architecture.projectRoot")))

    @Test
    fun `the compat trace can only be switched on by a debug build`() {
        val problems = DebugHookScan.compatTraceProblems(projectRoot)
        assertEquals(emptyList<String>(), problems) { problems.joinToString("\n") }
    }

    @Test
    fun `the stop runtime action is reachable only through the debug developer entries`() {
        val problems = DebugHookScan.stopRuntimeProblems(projectRoot)
        assertEquals(emptyList<String>(), problems) { problems.joinToString("\n") }
    }

    @Test
    fun `the scan finds the hooks it guards`() {
        val app = projectRoot.resolve(DebugHookScan.APP_SRC)
        check(app.resolve(DebugHookScan.TRACE_FILE).isRegularFile()) { "compat trace hook moved: ${DebugHookScan.TRACE_FILE}" }
        check(app.resolve(DebugHookScan.BINDINGS_FILE).isRegularFile()) { "settings bindings moved: ${DebugHookScan.BINDINGS_FILE}" }
        check(app.resolve(DebugHookScan.SECTIONS_FILE).isRegularFile()) { "developer section moved: ${DebugHookScan.SECTIONS_FILE}" }
    }

    @Test
    fun `the scan flags a trace switch or stop control that a release build could reach`(@TempDir root: Path) {
        val src = root.resolve(DebugHookScan.APP_SRC)
        write(src.resolve(DebugHookScan.TRACE_FILE), "fun f(debug: Boolean) = if (File(d, S).exists()) mapOf(\"LETTA_COMPAT_TRACE\" to \"1\") else emptyMap()")
        write(src.resolve("release/java/a/Env.kt"), "val e = mapOf(\"LETTA_COMPAT_TRACE\" to \"1\")")
        write(src.resolve(DebugHookScan.BINDINGS_FILE), "val d = DeveloperDestinations(a, b, inputs.onStopRuntime)")
        write(src.resolve("main/java/a/Other.kt"), "fun g(h: Host) = h.stopByUser()\nval v = viewModel::stopLocalRuntime")

        assertEquals(
            listOf(
                "android-compose/app/src/main/java/com/letta/mobile/runtime/local/RuntimeLifecycleLog.kt: " +
                    "the compat trace must be gated by `debug &&` with a BuildConfig.DEBUG default",
                "android-compose/app/src/main/java/com/letta/mobile/ui/screens/config/AndroidSettingsBindings.kt: " +
                    "the stop control must be handed over only inside `if (BuildConfig.DEBUG)`",
                "android-compose/app/src/main/java/a/Other.kt: stopByUser outside ConfigViewModel.stopLocalRuntime",
                "android-compose/app/src/main/java/a/Other.kt: stopLocalRuntime bound outside SettingsScreen.kt",
                "android-compose/app/src/release/java/a/Env.kt: names LETTA_COMPAT_TRACE outside RuntimeLifecycleLog.kt",
            ).sorted(),
            (DebugHookScan.compatTraceProblems(root) + DebugHookScan.stopRuntimeProblems(root)).distinct().sorted(),
        )
    }

    private fun write(path: Path, text: String) {
        Files.createDirectories(path.parent)
        path.writeText(text)
    }
}

/** Finds where the on-device runtime's debug hooks are named, in every app source set a release variant may compile. */
internal object DebugHookScan {
    const val APP_SRC = "android-compose/app/src"
    const val TRACE_FILE = "main/java/com/letta/mobile/runtime/local/RuntimeLifecycleLog.kt"
    const val BINDINGS_FILE = "main/java/com/letta/mobile/ui/screens/config/AndroidSettingsBindings.kt"
    const val SECTIONS_FILE = "main/java/com/letta/mobile/ui/screens/config/AndroidSettingsSections.kt"
    private const val VIEW_MODEL_FILE = "main/java/com/letta/mobile/ui/screens/config/ConfigViewModel.kt"
    private const val SETTINGS_SCREEN_FILE = "main/java/com/letta/mobile/ui/screens/config/SettingsScreen.kt"
    private const val TRACE_VARIABLE = "LETTA_COMPAT_TRACE"

    private fun productionFiles(root: Path): List<Pair<String, Path>> {
        val src = root.resolve(APP_SRC)
        if (!Files.isDirectory(src)) return emptyList()
        return Files.walk(src).use { walk ->
            walk.filter { it.isRegularFile() && it.fileName.toString().endsWith(".kt") }
                .map { root.relativize(it).invariantSeparatorsPathString to it }
                .filter { (_, path) -> !isTest(root, path) }
                .toList()
        }
    }

    private fun isTest(root: Path, file: Path): Boolean =
        root.resolve(APP_SRC).relativize(file).first().toString().contains("test", ignoreCase = true)

    fun compatTraceProblems(root: Path): List<String> = buildList {
        val traceFile = "$APP_SRC/$TRACE_FILE"
        for ((path, file) in productionFiles(root)) {
            if (path == traceFile) continue
            if (TRACE_VARIABLE in file.readText()) add("$path: names $TRACE_VARIABLE outside RuntimeLifecycleLog.kt")
        }
        val hook = root.resolve(traceFile).takeIf { it.isRegularFile() }?.readText().orEmpty()
        val gated = Regex("""fun compatTraceEnvironment\([^)]*debug: Boolean = BuildConfig\.DEBUG\)[^=]*=\s*if \(debug &&""")
        if (hook.contains(TRACE_VARIABLE) && !gated.containsMatchIn(hook)) {
            add("$traceFile: the compat trace must be gated by `debug &&` with a BuildConfig.DEBUG default")
        }
    }

    fun stopRuntimeProblems(root: Path): List<String> = buildList {
        for ((path, file) in productionFiles(root)) {
            val text = file.readText()
            if ("stopByUser" in text && !path.endsWith(VIEW_MODEL_FILE)) {
                add("$path: stopByUser outside ConfigViewModel.stopLocalRuntime")
            }
            if ("stopLocalRuntime" in text && !path.endsWith(VIEW_MODEL_FILE) && !path.endsWith(SETTINGS_SCREEN_FILE)) {
                add("$path: stopLocalRuntime bound outside SettingsScreen.kt")
            }
        }
        val bindings = root.resolve("$APP_SRC/$BINDINGS_FILE").takeIf { it.isRegularFile() }?.readText().orEmpty()
        val guarded = Regex("""if \(BuildConfig\.DEBUG\) \{\s*DeveloperDestinations\([^)]*inputs\.onStopRuntime[^)]*\)\s*\} else \{\s*null""")
        if (bindings.contains("onStopRuntime") && !guarded.containsMatchIn(bindings)) {
            add("$APP_SRC/$BINDINGS_FILE: the stop control must be handed over only inside `if (BuildConfig.DEBUG)`")
        }
    }
}
