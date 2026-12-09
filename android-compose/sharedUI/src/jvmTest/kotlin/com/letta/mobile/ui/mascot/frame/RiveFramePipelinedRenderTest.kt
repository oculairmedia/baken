@file:OptIn(ExperimentalTestApi::class)

package com.letta.mobile.ui.mascot.frame

import androidx.compose.runtime.Composable
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.letta.mobile.avatar.core.model.MascotIdentity
import com.letta.mobile.avatar.core.model.MascotShape
import com.letta.mobile.avatar.rive.RiveWriteSink
import com.letta.mobile.ui.chat.AgentSphere
import com.letta.mobile.ui.mascot.MascotIdentityRegistry
import com.letta.mobile.ui.mascot.MascotSeat
import com.letta.mobile.ui.mascot.MascotSeatVacancy
import com.letta.mobile.ui.mascot.MascotStage
import com.letta.mobile.ui.mascot.MascotStillStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo

/**
 * The live frame loop renders through [RiveFrameScene.renderPipelinedImage], so a platform whose
 * readback is expensive can pipeline it, while everything that must match the scene's state exactly
 * - still capture - keeps the synchronous [RiveFrameScene.renderImage].
 */
class RiveFramePipelinedRenderTest {
    /**
     * A scene that records which render path each frame took, and the animation state each shown
     * frame held. [settleAfter] makes the scene settle once - the first advance to pass it - as a
     * reaction that plays out and finishes does.
     */
    private class CountingScene(private val settleAfter: Int? = null) : RiveFrameScene() {
        var pipelinedFrames = 0
        var synchronousFrames = 0

        /** The animation state of each shown frame, in order. */
        val shownStates = mutableListOf<Int>()
        val syncShownStates = mutableListOf<Int>()
        var state = 0
        private var pipelinedPendingState = -1
        private var settledOnce = false

        override val inputSink = RiveWriteSink { }

        override fun advance(step: RiveFrameStep) {
            state++
            if (!settledOnce && settleAfter != null && state >= settleAfter) {
                settledOnce = true
                settle()
            }
        }

        override fun renderImage(size: IntSize): Image {
            synchronousFrames++
            shownStates += state
            syncShownStates += state
            // A synchronous render seeds the pipeline, as the desktop bridge does: the frame it
            // shows becomes the next pipelined render's previous.
            pipelinedPendingState = state
            return blankImage(size)
        }

        /** The pipelined path hands back the previous render's state - except the first render. */
        override fun renderPipelinedImage(size: IntSize): Image {
            pipelinedFrames++
            shownStates += (if (pipelinedPendingState == -1) state else pipelinedPendingState)
            pipelinedPendingState = state
            return blankImage(size)
        }

        override fun pointer(event: RivePointerEvent) = Unit

        override fun close() = Unit
    }

    private class CountingRenderer(private val scene: CountingScene) : RiveFrameRenderer {
        override val available = true
        override val assetVersion = "test"
        override val dispatcher: CoroutineDispatcher = Dispatchers.Unconfined
        override val stillStore: MascotStillStore? = null

        override fun createScene(): RiveFrameScene = scene

        override fun encodePng(image: Image): ByteArray? = null
    }

    @Composable
    private fun CountingWindow(renderer: RiveFrameRenderer, registry: MascotIdentityRegistry) {
        ProvideFrameMascots(renderer, registry) {
            MascotSeat(AGENT_ID, MascotStage.COMPOSER_COMPANION, MASCOT_SIZE, empty = ::seatStandIn)
        }
    }

    @Composable
    private fun seatStandIn(vacancy: MascotSeatVacancy) {
        if (vacancy == MascotSeatVacancy.NO_MASCOT) AgentSphere(MASCOT_SIZE)
    }

    @Test
    fun theLiveFrameLoopRendersPipelinedFrames() = runComposeUiTest {
        mainClock.autoAdvance = false
        val scene = CountingScene()
        val registry = MascotIdentityRegistry().apply { update(mapOf(AGENT_ID to identity)) }

        setContent { CountingWindow(CountingRenderer(scene), registry) }
        repeat(5) {
            mainClock.advanceTimeByFrame()
            waitForIdle()
        }

        assertTrue(scene.pipelinedFrames > 0, "the live loop draws through the pipelined render")
        assertEquals(0, scene.synchronousFrames, "a moving live mascot never takes the synchronous path")
    }

    @Test
    fun theSettledFrameRendersItsFinalPoseSynchronously() = runComposeUiTest {
        mainClock.autoAdvance = false
        val scene = CountingScene(settleAfter = 2)
        val registry = MascotIdentityRegistry().apply { update(mapOf(AGENT_ID to identity)) }

        setContent { CountingWindow(CountingRenderer(scene), registry) }
        repeat(6) {
            mainClock.advanceTimeByFrame()
            waitForIdle()
        }

        assertTrue(scene.pipelinedFrames > 0, "the moving frames draw through the pipelined render")
        assertEquals(1, scene.synchronousFrames, "the frame that settles the scene is rendered synchronously")
        assertEquals(
            2,
            scene.syncShownStates.single(),
            "the settled pose - not the frame before it - is what the synchronous frame shows",
        )
    }

    @Test
    fun stillCaptureRendersThisFrameSynchronously() = runTest {
        val scene = CountingScene()
        val capture = FrameStillCapture(CountingRenderer(scene))

        capture.capture(identity)

        assertEquals(1, scene.synchronousFrames, "a still is captured from this frame's pixels")
        assertEquals(0, scene.pipelinedFrames, "still capture never takes the pipelined path")
    }

    private val identity = MascotIdentity(MascotShape.entries.first(), TEST_COLOR)

    private companion object {
        const val AGENT_ID = "agent-a"
        const val TEST_COLOR = 0xFF00AA88.toInt()
        val MASCOT_SIZE: Dp = 40.dp

        fun blankImage(size: IntSize): Image {
            val info = ImageInfo(size.width, size.height, ColorType.RGBA_8888, ColorAlphaType.PREMUL)
            return Image.makeRaster(info, ByteArray(size.width * size.height * 4), size.width * 4)
        }
    }
}
