package com.letta.mobile.ui.mascot.frame

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import com.letta.mobile.avatar.rive.RiveInputSink
import kotlin.jvm.JvmInline
import com.letta.mobile.ui.mascot.MascotStillStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import org.jetbrains.skia.Image

/**
 * A platform's Rive renderer for the frame pipeline: it brings up scenes of the shipped mascot and
 * renders them offscreen; [RiveFrameSurface] copies each frame into the Compose layout. Desktop
 * implements it over the native bridge DLL, the web over `@rive-app/canvas-advanced` in an
 * OffscreenCanvas. Presence, time, gaze, sizing and stills are shared ([FrameMascotHost]).
 */
interface RiveFrameRenderer {
    /**
     * Whether scenes can be created. Cheap and read in composition; a renderer that loads
     * asynchronously backs it with Compose state so every mascot recomposes when it turns true.
     */
    val available: Boolean

    /** A short fingerprint of the mascot asset: a new file means new stills. Read once [available]. */
    val assetVersion: String

    /**
     * Where every scene call runs: desktop's one Rive thread (a D3D11 immediate context is
     * single-threaded), the browser's only thread on the web.
     */
    val dispatcher: CoroutineDispatcher

    /** Where captured stills are kept between launches; null keeps them in memory only. */
    val stillStore: MascotStillStore?

    /**
     * Brings the renderer up when that is asynchronous (the browser fetches its runtime and the
     * mascot); [available] turns true once it has. A renderer that cannot come up stays
     * unavailable and every mascot draws its fallback. [ProvideFrameMascots] calls it once, through
     * [bringUpSafely].
     */
    suspend fun prepare() = Unit

    /**
     * A new scene of the shipped mascot: the file loaded, its state machine and view model bound.
     * Called on [dispatcher]; throws when the renderer cannot create one.
     */
    fun createScene(): RiveFrameScene

    /** PNG bytes of a rendered still (premultiplied or not, as the image says). Off the render thread. */
    fun encodePng(image: Image): ByteArray?

    /**
     * Runs [release] where scene calls run, without waiting for it: teardown (closing a scene)
     * queues behind the frame work already there - an in-flight GPU readback - instead of blocking
     * the caller on it, and runs in the order it was posted. The default runs it at once, which is
     * right for a renderer on the caller's own thread (the browser); desktop queues it on its render
     * thread.
     */
    fun post(release: () -> Unit) = release()
}

/**
 * A scene call failed because the GPU did - a readback that could not be mapped, a render target
 * that could not be allocated, a device that was removed or reset - rather than because the scene
 * is broken. Worth a retry with a fresh scene ([FrameMascotEntry] retries a few times with a capped
 * backoff); any other failure from a scene call fails the mascot at once.
 */
class RiveDeviceFailure(message: String) : IllegalStateException(message)

/**
 * Whether this failure, or one it wraps, is a [RiveDeviceFailure]: a renderer that hands work to
 * its own thread may rethrow the scene's failure as the cause of an executor's wrapper.
 */
internal fun Throwable.isDeviceFailure(): Boolean = generateSequence(this) { it.cause }.any { it is RiveDeviceFailure }

/** Pointer events a scene hit-tests, in render pixels. */
enum class RivePointer { MOVE, DOWN, UP, EXIT }
/** One pointer event for a scene: what happened, and where in render pixels. */
data class RivePointerEvent(val kind: RivePointer, val position: Offset)

/** How far one advance moves a scene's state machine, in seconds of animation time. */
@JvmInline
value class RiveFrameStep(val seconds: Float)

/**
 * One offscreen Rive scene: a loaded file, its state machine and its view model. Every call but
 * [pointer] and the [inputSink] writes runs on the renderer's dispatcher; those two may be called
 * from the UI thread and the platform orders them behind the render work.
 */
abstract class RiveFrameScene {
    /** The view-model path [com.letta.mobile.avatar.rive.RiveAvatarRuntime] writes through. */
    abstract val inputSink: RiveInputSink

    /**
     * Advances the state machine by [step] and applies it to the artboard. A platform whose runtime
     * reports that nothing is left to animate calls [settle]; one that cannot tell never does.
     */
    abstract fun advance(step: RiveFrameStep)

    /** Renders the scene as it stands at [size] pixels: a new image the caller owns and closes. */
    abstract fun renderImage(size: IntSize): Image

    /**
     * Renders a frame for a live frame loop. A platform whose render has an expensive round trip
     * may pipeline it - handing back the previous frame's pixels so the readback does not stall
     * the GPU on this frame's work - while [renderImage] keeps returning this frame's, for still
     * captures and anything that must match the scene's state exactly. The default is
     * [renderImage]: pipelining is an optimization a platform opts into, never a behaviour change.
     */
    open fun renderPipelinedImage(size: IntSize): Image = renderImage(size)

    /** A pointer event, in render pixels. */
    abstract fun pointer(event: RivePointerEvent)

    /** Releases the scene; nothing touches it afterwards. */
    abstract fun close()

    private var lastFrameNanos = 0L

    /**
     * A frame of this scene has reached the screen. Lets the entry tell a scene that worked and then
     * lost its device (a fresh failure) from one that never drew at all (another failure in a row).
     * Written by the frame loop on the UI thread; a plain field, so the per-frame write costs nothing.
     */
    internal var hasDrawn: Boolean = false

    /** False once the scene [settle]d, true again when [wake] has something that may move it. */
    private data class MotionState(
        val generation: Long = 0L,
        val moving: Boolean = true,
        val resuming: Boolean = false,
    )

    private val motion = MutableStateFlow(MotionState())

    /** The last advance left nothing to animate: no frame is worth drawing until [wake]. */
    val settled: Boolean get() = !motion.value.moving

    /** Called from [advance] when the runtime reports the state machine has nothing left to play. */
    protected fun motionGeneration(): Long = motion.value.generation

    /** A delayed native result must not settle over a newer input or pointer wake. */
    protected fun settleIfUnchanged(generation: Long) {
        motion.update { state -> if (state.generation == generation) state.copy(moving = false) else state }
    }

    protected fun settle() = settleIfUnchanged(motionGeneration())

    /**
     * Something that can move a settled scene happened - an input write or a pointer event - so
     * the surfaces drawing it play again. Free when the scene is already moving.
     */
    fun wake() {
        motion.update { state ->
            state.copy(
                generation = state.generation + 1,
                moving = true,
                resuming = state.resuming || !state.moving,
            )
        }
    }

    /**
     * The frame loop is starting again after it stopped asking for frames (the mascot rested, or was
     * out of sight). If time was skipped meanwhile - the gap is longer than any real frame step - the
     * next advance is one frame's step, not the time it was away: a 100 ms step at once is the
     * character jumping. A loop that resumes without skipping (a restart for a new size, a second
     * surface of a scene another surface kept moving) keeps real time.
     */
    internal fun resume() {
        motion.update { it.copy(resuming = true) }
    }

    /** Suspends while the scene is [settled]. */
    internal suspend fun awaitMotion() {
        motion.first { it.moving }
    }

    /**
     * Advances to the frame clock's [nowNanos] once per frame: a scene shared by several surfaces
     * (the sidebar and the hero draw the same agent) would otherwise be advanced by each of them
     * and run at a multiple of real time. On the renderer's dispatcher.
     */
    fun advanceTo(nowNanos: Long) {
        if (nowNanos == lastFrameNanos) return
        val resumed = consumeResume()
        val dt = if (lastFrameNanos == 0L) 0f else stepSeconds(nowNanos - lastFrameNanos, resumed)
        lastFrameNanos = nowNanos
        if (dt > 0f) advance(RiveFrameStep(dt))
    }

    /** Takes the pending [resume] (or [wake] from rest), if any: true when this advance follows one. */
    private fun consumeResume(): Boolean {
        var motionState = motion.value
        while (motionState.resuming && !motion.compareAndSet(motionState, motionState.copy(resuming = false))) {
            motionState = motion.value
        }
        return motionState.resuming
    }

    /**
     * The step for an advance [gapNanos] after the last. Real time, capped at [MAX_STEP_SECONDS] -
     * except right after the loop paused, when a gap past that cap is time skipped, not time played,
     * and the scene picks up one frame on.
     */
    private fun stepSeconds(gapNanos: Long, resumed: Boolean): Float {
        val gap = gapNanos / NANOS_PER_SECOND
        return if (resumed && gap > MAX_STEP_SECONDS) ONE_FRAME_SECONDS else gap.coerceIn(0f, MAX_STEP_SECONDS)
    }

    private companion object {
        const val NANOS_PER_SECOND = 1e9f

        /** A slow frame advances at most this much: a longer step reads as a jump, not as motion. */
        const val MAX_STEP_SECONDS = 0.05f

        /** A settled scene picks up where it stopped: its first step back is one 60 Hz frame. */
        const val ONE_FRAME_SECONDS = 1f / 60f
    }
}
