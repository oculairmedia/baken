package ca.oculair.baken.data.voice.plugin

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Production Kotlin/Java only: packaged license resources and test fixtures are not UI code. */
class SpeechBoundaryTest {
    private val forbidden = Regex("neutts|neuphonic|miskal|freyavoice|huggingface\\.co/[^/]+/[^/]+/resolve/", RegexOption.IGNORE_CASE)

    private fun leaks(source: String) = forbidden.containsMatchIn(source)

    @Test fun plantedNameIsRejected() {
        assertTrue(leaks("val title = \"NeuTTS Open License 1.1\""))
    }

    @Test fun platformCodeUsesCatalog() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { it.resolve("sharedUI/src").isDirectory }
        val failures = mutableListOf<String>()
        for (module in listOf("sharedUI", "app", "desktop")) {
            val sources = root.resolve("$module/src").walkTopDown()
                .onEnter { !it.name.contains("test", ignoreCase = true) }
                .filter { it.extension in setOf("kt", "java") }
            for (file in sources) {
                val path = file.relativeTo(root).invariantSeparatorsPath
                val content = file.readText()
                val probe = "desktop/src/main/kotlin/ca/oculair/baken/desktop/probes/DesktopNativeProbes.kt"
                val checked = if (path == probe) content.replace("listOf(\"neutts\", \"neutts_bridge\")", "") else content
                if (leaks(checked)) failures.add(path)
            }
        }
        assertEquals(emptyList(), failures)
    }

    private val declaration = Regex("""SpeechManifest\s*\(|https://[^\s]+/resolve/|class \w*Decoder\b|: BatchDecoder\b""")

    @Test fun detectsPlatformEngines() {
        assertTrue(declaration.containsMatchIn("val engine = SpeechManifest(id = name)"))
        assertTrue(declaration.containsMatchIn("https://models.invalid/en/resolve/version/model"))
        assertTrue(declaration.containsMatchIn("class PlatformDecoder : BatchDecoder"))
    }

    @Test fun sharedEnginesOnly() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }
            .first { it.resolve("sharedLogic/src").isDirectory }
        for (module in listOf("sharedLogic", "sharedUI", "app", "desktop")) {
            val sources = root.resolve("$module/src")
            val sets = checkNotNull(sources.listFiles()).filter { platform(module, it.name) }
            assertTrue(sets.isNotEmpty(), module)
            sets.forEach { dir ->
                dir.walkTopDown().filter { it.extension == "kt" }.forEach {
                    assertFalse(declaration.containsMatchIn(it.readText()), it.path)
                }
            }
        }
    }

    private fun platform(module: String, name: String) = when (module) {
        "app", "desktop" -> !name.contains("test", ignoreCase = true)
        else -> name in setOf("androidMain", "jvmMain", "wasmJsMain")
    }
}
