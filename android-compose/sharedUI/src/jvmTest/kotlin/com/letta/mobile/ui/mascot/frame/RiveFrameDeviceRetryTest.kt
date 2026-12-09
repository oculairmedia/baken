package com.letta.mobile.ui.mascot.frame

import androidx.compose.ui.unit.IntSize
import com.letta.mobile.avatar.core.model.MascotIdentity
import com.letta.mobile.avatar.rive.RiveAvatarContract
import com.letta.mobile.avatar.rive.RiveWrite
import com.letta.mobile.avatar.rive.RiveWriteSink
import com.letta.mobile.ui.mascot.MascotStillStore
import java.util.concurrent.ExecutionException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo

/**
 * A transient GPU failure - a readback that cannot be mapped, a device removed or reset - costs a
 * mascot its scene, not the agent's mascot for the rest of the session: the entry brings a fresh
 * scene up after a short backoff, and gives up only after [MAX_DEVICE_RETRIES] failures in a row.
 * A broken scene still fails at once.
 */
class RiveFrameDeviceRetryTest {
    private val identity = MascotIdentity.seeded("agent-a")

    private class RecordingScene : RiveFrameScene() {
        val writes = mutableListOf<RiveWrite>()

        override val inputSink = RiveWriteSink { writes += it }

        override fun advance(step: RiveFrameStep) = Unit

        override fun renderImage(size: IntSize): Image {
            val info = ImageInfo(size.width, size.height, ColorType.RGBA_8888, ColorAlphaType.PREMUL)
            return Image.makeRaster(info, ByteArray(size.width * size.height * 4), size.width * 4)
        }

        override fun pointer(event: RivePointerEvent) = Unit

        override fun close() = Unit
    }

    private class RecordingRenderer : RiveFrameRenderer {
        val scenes = mutableListOf<RecordingScene>()
        override val available = true
        override val assetVersion = "test"
        override val dispatcher: CoroutineDispatcher = Dispatchers.Unconfined
        override val stillStore: MascotStillStore? = null

        override fun createScene(): RiveFrameScene = RecordingScene().also { scenes += it }

        override fun encodePng(image: Image): ByteArray? = null
    }

    private fun deviceLost() = RiveDeviceFailure("rive_bridge_render_pipelined failed (2)")

    @Test
    fun oneDeviceFailureThenASuccessRecovers() = runTest {
        val renderer = RecordingRenderer()
        val entry = FrameMascotEntry(renderer, identity)
        entry.ensureLoaded()

        entry.onSceneFailure(deviceLost())
        assertFalse(entry.failed, "a device failure does not fail the mascot")
        assertTrue(entry.recovering, "it waits out the backoff for a fresh scene")
        assertNull(entry.scene, "and draws nothing from the lost scene meanwhile")

        entry.recover()
        assertFalse(entry.recovering)
        assertFalse(entry.failed)
        val replacement = assertNotNull(entry.scene, "the mascot is back")
        assertEquals(2, renderer.scenes.size, "on a scene of its own")
        val shape = RiveWrite.Enum(RiveAvatarContract.INPUT_SHAPE, RiveAvatarContract.shapeKey(identity.shape))
        assertEquals(shape, (replacement as RecordingScene).writes.first(), "re-seeded with the identity before anything else")
    }

    @Test
    fun aBrokenSceneStillFailsFast() = runTest {
        val renderer = RecordingRenderer()
        val entry = FrameMascotEntry(renderer, identity)
        entry.ensureLoaded()

        entry.onSceneFailure(IllegalStateException("rive_bridge_render failed (1)"))

        assertTrue(entry.failed, "a broken scene fails the mascot at once")
        assertFalse(entry.recovering, "with no retry")
        assertEquals(1, renderer.scenes.size)
    }

    @Test
    fun deviceFailuresInARowGiveUpAfterTheCap() = runTest {
        val renderer = RecordingRenderer()
        val entry = FrameMascotEntry(renderer, identity)
        entry.ensureLoaded()

        repeat(MAX_DEVICE_RETRIES) {
            entry.onSceneFailure(deviceLost())
            assertFalse(entry.failed, "failure ${it + 1} of $MAX_DEVICE_RETRIES is retried")
            entry.recover()
        }
        entry.onSceneFailure(deviceLost())

        assertTrue(entry.failed, "one failure past the cap, without a frame drawn in between, gives up")
        assertEquals(MAX_DEVICE_RETRIES + 1, renderer.scenes.size)
    }

    @Test
    fun aSceneThatDrewStartsTheCountAgain() = runTest {
        val entry = FrameMascotEntry(RecordingRenderer(), identity)
        entry.ensureLoaded()

        repeat(MAX_DEVICE_RETRIES + 2) {
            assertNotNull(entry.scene).hasDrawn = true
            entry.onSceneFailure(deviceLost())
            assertEquals(1, entry.deviceFailures, "a scene that drew before failing is a fresh failure")
            entry.recover()
        }
        assertFalse(entry.failed)
    }

    @Test
    fun aDeviceFailureIsRecognisedThroughAWrapper() {
        assertTrue(ExecutionException(deviceLost()).isDeviceFailure(), "a render thread's executor wraps the failure")
        assertFalse(ExecutionException(IllegalStateException("broken")).isDeviceFailure())
    }

    @Test
    fun theBackoffGrowsAndIsCapped() {
        assertEquals(250L, deviceRetryBackoff(1))
        assertTrue(deviceRetryBackoff(2) > deviceRetryBackoff(1), "each failure in a row waits longer")
        assertEquals(deviceRetryBackoff(MAX_DEVICE_RETRIES + 10), deviceRetryBackoff(MAX_DEVICE_RETRIES + 20), "up to a cap")
    }
}
