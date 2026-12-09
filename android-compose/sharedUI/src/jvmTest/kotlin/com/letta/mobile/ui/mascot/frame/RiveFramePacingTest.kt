package com.letta.mobile.ui.mascot.frame

import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.unit.IntSize
import com.letta.mobile.avatar.core.model.MascotIdentity
import com.letta.mobile.avatar.rive.RiveWriteSink
import com.letta.mobile.ui.mascot.MascotPlatformFacts
import com.letta.mobile.ui.mascot.MascotStillStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo

/**
 * letta-mobile-hv54v.14: a live surface asks for a frame only while one is worth drawing. A scene
 * whose runtime reports it has settled draws nothing more until something wakes it, and a surface
 * out of sight draws nothing until it is back. The loop's frame cap ([MASCOT_MIN_FRAME_INTERVAL_NANOS])
 * drops vsyncs that arrive faster than one drawn frame needs: the first frame is never dropped, and
 * a dropped vsync costs the scene nothing - the next drawn frame advances by the time that really
 * passed.
 */
class RiveFramePacingTest {
    /** Settles on any advance while [holdsStill]; records how far it was advanced. */
    private class SettlingScene : RiveFrameScene() {
        var holdsStill = false
        val steps = mutableListOf<Float>()
        var renderedFrames = 0
        var pipelinedFrames = 0

        override val inputSink = RiveWriteSink { }

        override fun advance(step: RiveFrameStep) {
            steps += step.seconds
            if (holdsStill) settle()
        }

        override fun renderImage(size: IntSize): Image {
            renderedFrames++
            return blank(size)
        }

        /** The pipelined path's one-frame delay is the thing under test: count it separately. */
        override fun renderPipelinedImage(size: IntSize): Image {
            pipelinedFrames++
            return blank(size)
        }

        fun blank(size: IntSize): Image {
            val info = ImageInfo(size.width, size.height, ColorType.RGBA_8888, ColorAlphaType.PREMUL)
            return Image.makeRaster(info, ByteArray(size.width * size.height * 4), size.width * 4)
        }

        override fun pointer(event: RivePointerEvent) = Unit

        override fun close() = Unit

        val renderRequests: Int get() = renderedFrames + pipelinedFrames
    }

    private class DelayedSettlingScene : RiveFrameScene() {
        override val inputSink = RiveWriteSink { }
        override fun advance(step: RiveFrameStep) = Unit
        override fun renderImage(size: IntSize): Image = error("not drawn in this test")
        override fun pointer(event: RivePointerEvent) = Unit
        override fun close() = Unit

        fun beginAdvance() = motionGeneration()
        fun completeAdvance(generation: Long) = settleIfUnchanged(generation)
    }

    private class SettlingRenderer : RiveFrameRenderer {
        override val available = true
        override val assetVersion = "test"
        override val dispatcher: CoroutineDispatcher = Dispatchers.Unconfined
        override val stillStore: MascotStillStore? = null

        override fun createScene(): RiveFrameScene = SettlingScene()

        override fun encodePng(image: Image): ByteArray? = null
    }

    private class Loop(val scene: SettlingScene, val clock: BroadcastFrameClock) {
        val visible = mutableStateOf(true)
        var frames = 0
        private var now = 0L

        /** Offers the loop one vsync, one frame interval after the last. */
        fun TestScope.vsync() {
            now += FRAME_NANOS
            clock.sendFrame(now)
            runCurrent()
        }
    }

    private fun TestScope.startLoop(scene: SettlingScene = SettlingScene()): Loop {
        val loop = Loop(scene, BroadcastFrameClock())
        backgroundScope.launch(loop.clock) {
            scene.playFrames(loop.visible) { now ->
                scene.advanceTo(now)
                scene.renderPipelinedImage(IntSize(1, 1)).close()
                loop.frames++
            }
        }
        runCurrent()
        return loop
    }

    @Test
    fun aSettledSceneAsksForNoFrameUntilAnInputWakesIt() = runTest {
        val entry = FrameMascotEntry(SettlingRenderer(), MascotIdentity.seeded("agent-a"))
        entry.ensureLoaded()
        val loop = startLoop(assertIs<SettlingScene>(entry.scene))
        with(loop) {
            vsync()
            vsync()
            assertEquals(2, frames)

            scene.holdsStill = true
            vsync()
            assertTrue(scene.settled)
            assertEquals(3, frames)
            assertEquals(
                frames,
                scene.renderRequests,
                "the final frame is requested before playback pauses",
            )
            repeat(5) { vsync() }
            assertEquals(3, frames, "a settled scene draws nothing more")
            assertEquals(3, scene.renderRequests, "the final painted frame remains in place")
            assertFalse(clock.hasAwaiters, "and asks the clock for nothing")

            // A write through the entry (here the reduced-motion input) wakes it.
            scene.holdsStill = false
            entry.setPlatformFacts(MascotPlatformFacts(reduceMotion = true))
            assertFalse(scene.settled)
            runCurrent()
            vsync()
            vsync()
            assertEquals(5, frames, "frames resume once the scene is woken")
            assertEquals(5, scene.renderRequests)
            assertEquals(ONE_FRAME_SECONDS, scene.steps[scene.steps.size - 2], 1e-6f, "picking up one frame on, not the idle gap")
        }
    }

    @Test
    fun aLateNativeSettleCannotOverwriteANewerWake() {
        val scene = DelayedSettlingScene()
        val initial = scene.beginAdvance()
        scene.completeAdvance(initial)
        assertTrue(scene.settled)

        val delayedSettle = scene.beginAdvance()
        scene.wake()
        scene.completeAdvance(delayedSettle)

        assertFalse(scene.settled, "an input wake after advance must beat its delayed settled result")
        scene.completeAdvance(scene.beginAdvance())
        assertTrue(scene.settled, "a later current advance still settles normally")
    }

    @Test
    fun aSurfaceOutOfSightAsksForNoFrameUntilItIsBack() = runTest {
        val loop = startLoop()
        with(loop) {
            vsync()
            visible.value = false
            Snapshot.sendApplyNotifications()
            vsync()
            runCurrent()
            val hidden = frames
            repeat(5) { vsync() }
            assertEquals(hidden, frames, "nothing drawn while out of sight")

            visible.value = true
            Snapshot.sendApplyNotifications()
            runCurrent()
            vsync()
            assertEquals(hidden + 1, frames, "back in sight, it draws again")
        }
    }

    @Test
    fun aVsyncFasterThanTheFrameCapIsDroppedAndTheSceneKeepsRealTime() = runTest {
        // 60 Hz vsyncs against a 30 fps cap: only every second vsync is worth drawing.
        val loop = Loop(SettlingScene(), BroadcastFrameClock())
        backgroundScope.launch(loop.clock) {
            loop.scene.playFrames(loop.visible) { now ->
                loop.scene.advanceTo(now)
                loop.scene.renderPipelinedImage(IntSize(1, 1)).close()
                loop.frames++
            }
        }
        runCurrent()
        with(loop) {
            var now = 0L
            fun fast() {
                now += FAST_FRAME_NANOS
                clock.sendFrame(now)
                runCurrent()
            }

            fast()
            assertEquals(1, frames, "the first frame is drawn the moment one is worth drawing")

            fast()
            fast()
            assertEquals(1, frames, "a vsync inside the frame interval is dropped, not drawn")

            fast()
            assertEquals(2, frames, "the first vsync past the interval draws")
            // The dropped vsyncs cost the scene nothing: the second drawn frame advanced by the
            // three vsyncs that passed (48 ms), not by one frame's step.
            assertEquals(0.048f, scene.steps.single(), 1e-6f, "the scene keeps real time at the lower rate")

            fast()
            assertEquals(2, frames, "and the cap holds again after a drawn frame")
        }
    }

    private companion object {
        const val FAST_FRAME_NANOS = 16_000_000L
        const val FRAME_NANOS = MASCOT_MIN_FRAME_INTERVAL_NANOS
        const val ONE_FRAME_SECONDS = 1f / 60f
    }
}
