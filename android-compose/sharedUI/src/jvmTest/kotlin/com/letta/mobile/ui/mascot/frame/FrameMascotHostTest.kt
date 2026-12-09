package com.letta.mobile.ui.mascot.frame

import androidx.compose.ui.unit.IntSize
import com.letta.mobile.avatar.core.model.MascotIdentity
import com.letta.mobile.avatar.rive.RiveAvatarContract
import com.letta.mobile.avatar.rive.RiveWrite
import com.letta.mobile.avatar.rive.RiveWriteSink
import com.letta.mobile.ui.mascot.MascotStillStore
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

class FrameMascotHostTest {
    private class RecordingScene : RiveFrameScene() {
        val writes = mutableListOf<RiveWrite>()
        var advanced = 0f
        var closed = false

        override val inputSink = RiveWriteSink { writes += it }

        override fun advance(step: RiveFrameStep) {
            advanced += step.seconds
        }

        override fun renderImage(size: IntSize): Image {
            val info = ImageInfo(size.width, size.height, ColorType.RGBA_8888, ColorAlphaType.PREMUL)
            return Image.makeRaster(info, ByteArray(size.width * size.height * 4), size.width * 4)
        }

        override fun pointer(event: RivePointerEvent) = Unit

        override fun close() {
            closed = true
        }
    }

    /** Whether the fake renderer can bring a scene up. */
    private enum class SceneBringUp { WORKS, FAILS }

    /** How the fake renderer runs posted teardown: at once, or held until [FakeRenderer.runPosted]. */
    private enum class PostMode { IMMEDIATE, QUEUED }

    private class FakeRenderer(
        private val bringUp: SceneBringUp = SceneBringUp.WORKS,
        private val postMode: PostMode = PostMode.IMMEDIATE,
    ) : RiveFrameRenderer {
        val scenes = mutableListOf<RecordingScene>()
        private val posted = ArrayDeque<() -> Unit>()
        override val available = true
        override val assetVersion = "test"
        override val dispatcher: CoroutineDispatcher = Dispatchers.Unconfined
        override val stillStore: MascotStillStore? = null

        override fun createScene(): RiveFrameScene {
            check(bringUp == SceneBringUp.WORKS) { "no renderer" }
            return RecordingScene().also { scenes += it }
        }

        override fun encodePng(image: Image): ByteArray = byteArrayOf(1, 2, 3)

        override fun post(release: () -> Unit) {
            if (postMode == PostMode.IMMEDIATE) release() else posted.addLast(release)
        }

        /** The render thread catching up: every queued release, in the order it was posted. */
        fun runPosted() {
            while (posted.isNotEmpty()) posted.removeFirst().invoke()
        }
    }

    @Test
    fun identityIsTheFirstWriteTheSceneSees() = runTest {
        val renderer = FakeRenderer()
        val entry = FrameMascotEntry(renderer, MascotIdentity.seeded("agent-a"))
        entry.ensureLoaded()
        val scene = assertNotNull(renderer.scenes.single())
        val shape = RiveWrite.Enum(RiveAvatarContract.INPUT_SHAPE, RiveAvatarContract.shapeKey(entry.identity.shape))
        assertEquals(shape, scene.writes.first())
        assertEquals(scene, entry.scene)
    }

    @Test
    fun aSceneThatCannotBeCreatedMarksTheEntryFailed() = runTest {
        val host = FrameMascotHost(FakeRenderer(SceneBringUp.FAILS))
        val entry = assertNotNull(host.entry("agent-a", MascotIdentity.seeded("agent-a")))
        entry.ensureLoaded()
        assertTrue((entry as FrameMascotEntry).failed)
        assertNull(host.entry("agent-a", MascotIdentity.seeded("agent-a")))
    }

    @Test
    fun advanceToStepsOncePerFrameAndCapsTheStep() {
        val scene = RecordingScene()
        scene.advanceTo(1_000_000_000L)
        scene.advanceTo(1_016_000_000L)
        scene.advanceTo(1_016_000_000L)
        assertEquals(0.016f, scene.advanced, 1e-6f)
        scene.advanceTo(61_016_000_000L)
        assertEquals(0.066f, scene.advanced, 1e-6f)
    }

    // A loop starting again after a rest steps one frame, not the time it was away.
    @Test
    fun aResumedSceneStepsOneFrame() {
        val scene = RecordingScene()
        scene.advanceTo(1_000_000_000L)
        scene.resume()
        scene.advanceTo(2_000_000_000L)
        assertEquals(1f / 60f, scene.advanced, 1e-6f)
    }

    // A loop that starts again without skipping any time - restarted for a new size, or a second
    // surface joining a scene another surface kept moving - keeps real time, not a slowed step.
    @Test
    fun aResumeThatSkippedNoTimeKeepsRealTime() {
        val scene = RecordingScene()
        scene.advanceTo(1_000_000_000L)
        scene.resume()
        scene.advanceTo(1_000_000_000L + MASCOT_MIN_FRAME_INTERVAL_NANOS)
        assertEquals(MASCOT_MIN_FRAME_INTERVAL_NANOS / 1e9f, scene.advanced, 1e-6f)
    }

    @Test
    fun stillsCaptureInOneWarmScene() = runTest {
        val renderer = FakeRenderer()
        assertNotNull(FrameMascotHost(renderer).stills)
        val capture = FrameStillCapture(renderer)
        assertNotNull(capture.capture(MascotIdentity.seeded("a")))
        assertNotNull(capture.capture(MascotIdentity.seeded("b")))
        assertEquals(1, renderer.scenes.size)
    }

    // The warm capture scene must not outlive the host: the native renderer frees its GPU device
    // and file cache only with its last scene.
    @Test
    fun closingReleasesTheWarmCaptureScene() = runTest {
        val renderer = FakeRenderer()
        val capture = FrameStillCapture(renderer)
        assertNotNull(capture.capture(MascotIdentity.seeded("a")))
        val warm = renderer.scenes.single()

        capture.close()

        assertTrue(warm.closed, "the warm scene is released")
        assertNull(capture.capture(MascotIdentity.seeded("b")), "and nothing is captured after")
        assertEquals(1, renderer.scenes.size, "so no scene is brought up again to leak")
    }

    @Test
    fun closeAllReleasesEveryLiveScene() = runTest {
        val renderer = FakeRenderer()
        val host = FrameMascotHost(renderer)
        val entry = assertNotNull(host.entry("agent-a", MascotIdentity.seeded("agent-a")))
        entry.ensureLoaded()

        host.closeAll()

        assertTrue(renderer.scenes.all { it.closed }, "no scene outlives the host")
    }

    // A desktop close waits for the frame in flight on the render thread; closeAll queues the
    // releases there instead of blocking the UI thread on them.
    @Test
    fun closeAllQueuesTheReleasesOnTheRendererInsteadOfWaiting() = runTest {
        val renderer = FakeRenderer(postMode = PostMode.QUEUED)
        val host = FrameMascotHost(renderer)
        val entry = assertNotNull(host.entry("agent-a", MascotIdentity.seeded("agent-a")))
        entry.ensureLoaded()
        val scene = renderer.scenes.single()

        host.closeAll()
        assertFalse(scene.closed, "closeAll returns before the renderer has run the release")
        assertNull((entry as FrameMascotEntry).scene, "though the entry lets go of the scene at once")

        renderer.runPosted()
        assertTrue(scene.closed, "the release runs on the renderer, in turn")
    }
}
