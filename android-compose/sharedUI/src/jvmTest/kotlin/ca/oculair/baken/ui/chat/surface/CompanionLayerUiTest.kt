@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.chat.surface

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.runtime.remember
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import ca.oculair.baken.ui.mascot.MascotStage
import ca.oculair.baken.ui.mascot.MascotTransport
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.runDesktopComposeUiTest
import ca.oculair.baken.ui.chat.surface.composer.COMPANION_TEST_AGENT
import ca.oculair.baken.ui.chat.surface.composer.CompanionAnchorOwner
import ca.oculair.baken.ui.chat.surface.composer.CompanionLayer
import ca.oculair.baken.ui.chat.surface.composer.CompanionSeatAnchors
import ca.oculair.baken.ui.chat.surface.composer.CompanionSeatOverlay
import ca.oculair.baken.ui.mascot.FakeMascotRenderer
import ca.oculair.baken.ui.mascot.FakeMascotShell
import ca.oculair.baken.ui.mascot.MascotEntry
import ca.oculair.baken.ui.mascot.MascotTransportLayer
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

class CompanionLayerUiTest {
    private object WhiteSquare : FakeMascotRenderer(observesPointer = false) {
        @Composable
        override fun Surface(entry: MascotEntry, modifier: Modifier, playing: Boolean) {
            Box(modifier.background(Color.White))
        }
    }

    private data class Sample(val width: Int, val alpha: Float)

    private fun ComposeUiTest.sample(): Sample {
        val pixels = onRoot().captureToImage().toPixelMap()
        val row = List(pixels.width) { pixels[it, 100].red }
        return Sample(row.count { it > 0f }, row.max())
    }

    @Test
    fun idleLayerShrinksAndFadesEvenAcrossReversals() = runDesktopComposeUiTest(width = 200, height = 200) {
        val shell = FakeMascotShell(COMPANION_TEST_AGENT, host = WhiteSquare, followsSeatRule = true)
        val weight = mutableFloatStateOf(0f)
        val anchors = CompanionSeatAnchors().apply {
            pageShown = 0f
            report(CompanionLayer.Docked, CompanionAnchorOwner(), Rect(76f, 76f, 124f, 124f))
        }
        var taps = 0
        setContent {
            shell.Provide {
                MascotTransportLayer(false, Modifier.background(Color.Black)) {
                    val source = remember { MutableInteractionSource() }
                    Box(Modifier.fillMaxSize().clickable(interactionSource = source, indication = null) { taps++ })
                    CompanionSeatOverlay(anchors, COMPANION_TEST_AGENT, { weight.floatValue }, {}, null)
                }
            }
        }
        waitForIdle()
        mainClock.autoAdvance = false
        val full = sample()
        assertTrue(full.width > 0 && full.alpha == 1f)
        val key = MascotTransport.SeatKey(COMPANION_TEST_AGENT, MascotStage.COMPOSER_COMPANION)
        // Freeze the original publication: Android need not report any more position changes.
        val publication = checkNotNull(shell.transport.seat(key))
        var previous = full
        val cycle = (0..20) + List(5) { 20 } + (20 downTo 0) + List(5) { 0 }
        for (step in (0..10) + (9 downTo 0) + cycle + cycle) {
            weight.floatValue = step / 20f
            mainClock.advanceTimeBy(16)
            waitForIdle()
            val next = sample()
            assertTrue(abs(previous.width - next.width) <= full.width / 3f, "$previous -> $next")
            assertTrue(abs(previous.alpha - next.alpha) <= 1f / 3f, "$previous -> $next")
            assertTrue(abs(next.alpha - (1f - weight.floatValue)) < 0.2f, "$step: $next")
            assertTrue(abs(publication.bounds.width - next.width) <= 2f, "$step: ${publication.bounds} vs $next")
            if (step == 20 && previous.width == 0) {
                assertTrue(publication.bounds.isEmpty)
                assertTrue(shell.registry.mascotBounds.values.none { !it.bounds.isEmpty })
                val before = taps
                onRoot().performTouchInput { click() }
                waitForIdle()
                assertTrue(taps == before + 1)
            }
            previous = next
        }
        assertTrue(previous == full)
    }
}
