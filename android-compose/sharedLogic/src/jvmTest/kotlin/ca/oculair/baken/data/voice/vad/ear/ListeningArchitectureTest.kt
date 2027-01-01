package ca.oculair.baken.data.voice.vad.ear

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/** Both capture adapters must share the same acoustic state machine. */
class ListeningArchitectureTest {
    @Test
    fun onlyListeningCoreBuildsCaptureState() {
        val root = File("src/commonMain/kotlin/ca/oculair/baken/data/voice")
        val owner = root.resolve("vad/ear/ListeningCore.kt")
        assertTrue(owner.isFile)
        val construct = Regex("""(?<!class )\b(TurnTracker|CaptureRecorder|HopSplitter)\s*\(""")
        val offenders = root.walkTopDown().filter { it.extension == "kt" && it != owner }
            .filter { construct.containsMatchIn(it.readText()) }.toList()
        assertTrue(offenders.isEmpty(), offenders.toString())
    }
}
