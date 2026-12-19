package ca.oculair.baken.architecture

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val HARNESS_MODULE = "android-compose/voice-test-harness"

/**
 * The scripted microphone (a debug build's stand-in for the device microphone, which plays a bundled speech clip)
 * must not exist in a shipping build. Variant structure enforces it and this test pins the structure:
 *
 * - the clip player, its switch and its clips live in `voice-test-harness`, which the app consumes only through
 *   `debugImplementation`; its receiver and assets are in that module's debug source set;
 * - the release source set holds a twin hook whose decorator is null and names nothing from the harness package;
 * - the only way the seam in shared code ([MicrophoneDecorator]) gets a value is that hook: no release-compiled
 *   source outside the debug-only harness implements it or names the harness package.
 *
 * A release build then also fails to compile if shared code reaches the harness package, which the build gate
 * runs (`:app:compilePlayReleaseKotlin`).
 */
class ScriptedMicrophoneReleaseIsolationTest {
    private val projectRoot: Path = Path.of(requireNotNull(System.getProperty("architecture.projectRoot")))

    @Test
    fun `no release-compiled source or asset names or holds the scripted microphone`() {
        val hits = ScriptedMicrophoneScan.hits(projectRoot)
        assertEquals(emptyList<String>(), hits) {
            "the scripted microphone must stay in app/src/debug or the debug-only voice-test-harness:\n${hits.joinToString("\n")}"
        }
    }

    @Test
    fun `the app consumes the harness only as a debug implementation`() {
        val build = projectRoot.resolve("android-compose/app/build.gradle.kts").readText()
        val configurations = Regex("""(?m)^\s*(\w+)\(project\(":voice-test-harness"\)\)""")
            .findAll(build)
            .map { it.groupValues[1] }
            .toList()

        assertEquals(listOf("debugImplementation"), configurations) {
            "voice-test-harness must have exactly one app dependency, declared as debugImplementation"
        }
    }

    @Test
    fun `the scan finds the harness code, the release twin and the seam it guards`() {
        val app = projectRoot.resolve("android-compose/app/src")
        val harness = projectRoot.resolve(HARNESS_MODULE)
        check(harness.resolve("src/main/java/ca/oculair/baken/debug/scriptedmic/ScriptedMicrophoneSource.kt").isRegularFile()) {
            "scripted source moved"
        }
        check(app.resolve("debug/java/ca/oculair/baken/debug/ScriptedMicrophoneHook.kt").isRegularFile()) { "debug hook moved" }
        check(app.resolve("release/java/ca/oculair/baken/debug/ScriptedMicrophoneHook.kt").isRegularFile()) { "release twin missing" }
        check(ScriptedMicrophoneScan.seamFiles(projectRoot).isNotEmpty()) { "the MicrophoneDecorator seam moved; update this test" }
    }

    @Test
    fun `the barge-in trigger is harness-internal and debug-only`() {
        val harness = projectRoot.resolve("$HARNESS_MODULE/src")
        val main = harness.resolve("main/java/ca/oculair/baken/debug/scriptedmic")
        check(main.resolve("ReplyAudible.kt").isRegularFile()) { "reply trigger moved out of the harness" }
        // The second clip is released by the call's own live.firstRendered telemetry mark: no intent can send it.
        val receiver = main.resolve("ScriptedMicrophoneReceiver.kt").readText()
        assertEquals(false, Regex("""getBooleanExtra\("(?!disarm)""").containsMatchIn(receiver)) { "the receiver must not carry a trigger extra" }
        val manifest = harness.resolve("debug/AndroidManifest.xml").readText()
        assertEquals(true, Regex("""ScriptedMicrophoneReceiver"[^>]*android:permission="android.permission.DUMP"""", RegexOption.DOT_MATCHES_ALL).containsMatchIn(manifest)) {
            "the receiver must be shell-only (DUMP permission) and declared in the harness's debug manifest"
        }
        val appMain = projectRoot.resolve("android-compose/app/src/main/AndroidManifest.xml").readText()
        assertEquals(false, appMain.contains("scriptedmic")) { "the app's main manifest must not declare the receiver" }
        val harnessMain = harness.resolve("main/AndroidManifest.xml").readText()
        assertEquals(false, harnessMain.contains("scriptedmic")) { "the harness's main manifest must not declare the receiver" }
    }

    @Test
    fun `the release twin has no decorator`() {
        val twin = projectRoot.resolve("android-compose/app/src/release/java/ca/oculair/baken/debug/ScriptedMicrophoneHook.kt").readText()
        assertEquals(true, Regex("""val decorator: MicrophoneDecorator\? = null""").containsMatchIn(twin)) {
            "the release hook must be 'val decorator: MicrophoneDecorator? = null'"
        }
    }

    @Test
    fun `the scan flags a release source that implements the seam or names the harness package`(@TempDir root: Path) {
        val src = root.resolve("android-compose/app/src")
        write(src.resolve("release/java/a/Twin.kt"), "import ca.oculair.baken.debug.scriptedmic.ScriptedClips\nobject Twin")
        write(src.resolve("main/java/a/Impl.kt"), "class Impl : MicrophoneDecorator { override fun wrap() = Unit }")
        write(src.resolve("main/java/a/Impl2.kt"), "val x = MicrophoneDecorator { _, m -> m }")
        write(src.resolve("main/assets/scripted-mic/clip.wav"), "RIFF")
        write(src.resolve("main/AndroidManifest.xml"), "<receiver android:name=\".debug.scriptedmic.ScriptedMicrophoneReceiver\" />")
        write(src.resolve("main/java/a/Fires.kt"), "fun f() = TelemetryReplyAudible().let { }")
        write(src.resolve("debug/java/a/Ok.kt"), "class Ok : MicrophoneDecorator")
        write(root.resolve("$HARNESS_MODULE/src/main/java/a/AlsoOk.kt"), "class AlsoOk : MicrophoneDecorator")
        write(root.resolve("android-compose/sharedLogic/src/androidMain/kotlin/b/Fine.kt"), "fun interface MicrophoneDecorator { fun wrap() }")

        val hits = ScriptedMicrophoneScan.hits(root)

        assertEquals(
            listOf(
                "android-compose/app/src/main/AndroidManifest.xml: names the scripted microphone",
                "android-compose/app/src/main/assets/scripted-mic/clip.wav: a scripted-microphone asset outside the debug source set",
                "android-compose/app/src/main/java/a/Fires.kt: names the scripted microphone",
                "android-compose/app/src/main/java/a/Impl.kt: implements MicrophoneDecorator outside the debug source set",
                "android-compose/app/src/main/java/a/Impl2.kt: implements MicrophoneDecorator outside the debug source set",
                "android-compose/app/src/release/java/a/Twin.kt: names the scripted microphone",
            ),
            hits.sorted(),
        )
    }

    private fun write(path: Path, text: String) {
        Files.createDirectories(path.parent)
        path.writeText(text)
    }
}

/** Finds scripted-microphone code, assets and implementations of its seam in source sets a release variant compiles or packages. */
internal object ScriptedMicrophoneScan {
    private const val SEAM = "MicrophoneDecorator"
    private val SOURCE_EXTENSIONS = setOf("kt", "xml", "kts", "pro")
    private val debugPackage = Regex("""\bscriptedmic\b|ScriptedMicrophone(?!Hook\b)|ScriptedClips|TelemetryReplyAudible|ReplyAudible""")
    private val implementation = Regex("""(?::|,)\s*$SEAM\b(?!\s*\?)|\b$SEAM\s*\{|\bobject\s*:\s*$SEAM""")

    /**
     * Sources a release app never compiles or packages. The harness's main/debug source sets are debug-only
     * because `the app consumes the harness only as a debug implementation` pins its sole app dependency.
     * A harness release source set is deliberately not exempt: adding one must be reviewed here.
     */
    private fun isDebugOnly(relative: String): Boolean =
        relative.startsWith("android-compose/app/src/debug/") ||
            relative.startsWith("$HARNESS_MODULE/src/main/") ||
            relative.startsWith("$HARNESS_MODULE/src/debug/")

    fun hits(root: Path): List<String> = buildList {
        val modules = root.resolve("android-compose")
        Files.walk(modules).use { walk ->
            walk.filter { it.isRegularFile() && relative(root, it).contains("/src/") && !relative(root, it).contains("/build/") }
                .forEach { file ->
                    val path = relative(root, file)
                    if (isDebugOnly(path) || isTest(path)) return@forEach
                    scan(path, file)?.let(::add)
                    if (path.contains("/assets/scripted-mic/")) add("$path: a scripted-microphone asset outside the debug source set")
                }
        }
    }.distinct()

    /** Files that declare the seam (shared code), for the "scan still finds it" check. */
    fun seamFiles(root: Path): List<Path> = Files.walk(root.resolve("android-compose")).use { walk ->
        walk.filter { it.isRegularFile() && it.name == "MicrophoneDecorator.kt" }.toList()
    }

    private fun scan(path: String, file: Path): String? {
        if (path.substringAfterLast('.') !in SOURCE_EXTENSIONS) return null
        val text = file.readText()
        return when {
            debugPackage.containsMatchIn(text) -> "$path: names the scripted microphone"
            path.endsWith(".kt") && implementsSeam(text) -> "$path: implements $SEAM outside the debug source set"
            else -> null
        }
    }

    private fun implementsSeam(text: String): Boolean = !text.declaresSeam() && implementation.containsMatchIn(text.removeComments())

    private fun String.declaresSeam(): Boolean = Regex("""fun\s+interface\s+$SEAM\b""").containsMatchIn(this)

    private fun String.removeComments(): String = replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "").replace(Regex("""//.*"""), "")

    private fun isTest(path: String): Boolean = path.substringAfter("/src/").substringBefore('/').contains("test", ignoreCase = true)

    private fun relative(root: Path, file: Path): String = root.relativize(file).invariantSeparatorsPathString
}
