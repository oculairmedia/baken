@file:OptIn(ExperimentalTestApi::class)

package com.letta.mobile.ui.mascot.frame

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.letta.mobile.avatar.rive.RiveWriteSink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo

/**
 * A live surface that a clipping ancestor hides entirely - a scroll container or a clipped panel
 * that has moved it out of view - draws nothing: the surface's visibility is its bounds in the
 * window after every clipping ancestor, so a mascot nobody can see costs no frames.
 */
class RiveFrameVisibilityUiTest {
    /** Never settles, so only visibility can stop its frames; counts every render. */
    private class CountingScene : RiveFrameScene() {
        var renders = 0

        override val inputSink = RiveWriteSink { }

        override fun advance(step: RiveFrameStep) = Unit

        override fun renderImage(size: IntSize): Image {
            renders++
            val info = ImageInfo(size.width, size.height, ColorType.RGBA_8888, ColorAlphaType.PREMUL)
            return Image.makeRaster(info, ByteArray(size.width * size.height * 4), size.width * 4)
        }

        override fun pointer(event: RivePointerEvent) = Unit

        override fun close() = Unit
    }

    /** A [TILE] that clips (or not) and a surface placed wholly beside it. */
    private fun ComposeUiTest.showBesideTile(scene: CountingScene, clipped: Boolean) {
        mainClock.autoAdvance = false
        setContent {
            Box(Modifier.requiredSize(TILE).then(if (clipped) Modifier.clipToBounds() else Modifier)) {
                RiveFrameSurface(scene, Dispatchers.Unconfined, Modifier.requiredSize(TILE).offset(x = TILE * 2))
            }
        }
    }

    private fun ComposeUiTest.advanceFrames(count: Int) = repeat(count) {
        mainClock.advanceTimeByFrame()
        waitForIdle()
    }

    @Test
    fun aFullyClippedSurfaceStopsRequestingFrames() = runComposeUiTest {
        val scene = CountingScene()
        showBesideTile(scene, clipped = true)
        advanceFrames(SETTLING_FRAMES)
        val parked = scene.renders

        advanceFrames(WATCHED_FRAMES)

        assertEquals(parked, scene.renders, "a surface its clipping ancestor hides draws nothing")
        assertTrue(parked <= 1, "beyond, at most, the frame already asked for when it was laid out: $parked")
    }

    @Test
    fun theSameSurfaceUnclippedKeepsDrawing() = runComposeUiTest {
        val scene = CountingScene()
        showBesideTile(scene, clipped = false)
        advanceFrames(SETTLING_FRAMES)
        val before = scene.renders

        advanceFrames(WATCHED_FRAMES)

        assertTrue(scene.renders > before, "in sight, the moving scene keeps drawing")
    }

    private companion object {
        val TILE: Dp = 40.dp
        const val SETTLING_FRAMES = 4
        const val WATCHED_FRAMES = 20
    }
}
