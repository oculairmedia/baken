package ca.oculair.baken.data.voice.plugin

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Platform code supplies device bindings, not engines. */
class SpeechBoundaryTest {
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
