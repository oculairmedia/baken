package ca.oculair.baken.data.voice.plugin

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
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
                .onEnter { !it.name.endsWith("Test", ignoreCase = true) }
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
}
