package ca.oculair.baken.ui.perf

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PassivePerfDrawTest {
    @Test
    fun switchesAreInertWithoutAReport() {
        val run = UnattendedPerfRun(null) { error("No diagnostic property should be read") }
        assertEquals(emptySet(), run.disabledDrawCandidates)
        assertEquals(Modifier, run.drawProbe)
    }

    @Test
    fun drawingIncrementsTheCountWithoutSchedulingAnotherFrame() {
        val run = UnattendedPerfRun(Path.of("unused")) { "true" }
        val scene = ImageComposeScene(width = 32, height = 32) {
            Box(Modifier.fillMaxSize().then(run.drawProbe))
        }
        try {
            assertEquals(0L, run.drawCount)
            repeat(8) { scene.render((it + 1) * 16_000_000L) }
            assertTrue(run.drawCount > 0, "The scene did not invoke the draw probe")
            assertFalse(scene.hasInvalidations())
        } finally {
            scene.close()
        }
    }
}
