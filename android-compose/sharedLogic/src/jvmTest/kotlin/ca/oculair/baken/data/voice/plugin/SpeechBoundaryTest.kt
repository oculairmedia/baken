package ca.oculair.baken.data.voice.plugin

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse

/** Platform code supplies device bindings, not engines. */
class SpeechBoundaryTest {
    @Test fun sharedEnginesOnly() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }
            .first { it.resolve("sharedLogic/src").isDirectory }
        val declaration = Regex("""SpeechManifest\s*\(|https://[^\s]+/resolve/|class \w*Decoder\b|: BatchDecoder\b""")
        for (module in listOf("sharedLogic", "sharedUI")) {
            root.resolve("$module/src").walkTopDown().filter {
                it.extension == "kt" && it.path.replace(File.separatorChar, '/').contains("/voice/") &&
                    it.toRelativeString(root).split(File.separatorChar)[2] in setOf("androidMain", "jvmMain", "wasmJsMain")
            }.forEach { assertFalse(declaration.containsMatchIn(it.readText()), it.path) }
        }
    }
}
