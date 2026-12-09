package com.letta.mobile.ui.mascot.frame

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntSize
import com.letta.mobile.avatar.core.model.AvatarState
import com.letta.mobile.avatar.core.model.MascotIdentity
import com.letta.mobile.avatar.rive.MASCOT_MODEL
import com.letta.mobile.avatar.rive.RiveAvatarContract
import com.letta.mobile.avatar.rive.RiveAvatarRuntime
import com.letta.mobile.avatar.rive.RiveInputSink
import com.letta.mobile.avatar.rive.RiveWrite
import com.letta.mobile.avatar.rive.RiveWriteSink
import com.letta.mobile.ui.mascot.MascotEntries
import com.letta.mobile.ui.mascot.MascotEntry
import com.letta.mobile.ui.mascot.MascotHost
import com.letta.mobile.ui.mascot.MascotStills
import com.letta.mobile.util.runCatchingCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A live mascot drawn through the frame pipeline: this agent's offscreen scene plus the shared
 * runtime and director over it. The scene does not exist until the first surface draws the agent:
 * [load] brings it up on the renderer's dispatcher and [scene] turns non-null - Compose state, so
 * the surface that was waiting recomposes into it. Input writes made before then are kept in order
 * and replayed onto the scene, so the identity written at creation is the first thing the scene
 * sees, before its first advance (a body drawn before it has a colour is black).
 */
class FrameMascotEntry private constructor(
    private val renderer: RiveFrameRenderer,
    identity: MascotIdentity,
    private val sink: DeferredSink,
    private val rive: RiveAvatarRuntime,
) : MascotEntry(rive, identity, applyState = { state: AvatarState -> rive.applyState(state) }) {
    private constructor(renderer: RiveFrameRenderer, identity: MascotIdentity, sink: DeferredSink) :
        this(renderer, identity, sink, RiveAvatarRuntime(sink.sink))

    constructor(renderer: RiveFrameRenderer, identity: MascotIdentity) : this(renderer, identity, DeferredSink())

    /** The scene once [load] has brought it up; null (nothing drawn) until then. */
    var scene: RiveFrameScene? by mutableStateOf(null)
        private set

    /** The scene could not be created: the host stops offering this entry and surfaces draw their fallback. */
    var failed: Boolean by mutableStateOf(false)
        private set

    /**
     * The scene was lost to a [RiveDeviceFailure] and a fresh one is due: surfaces draw nothing for
     * the backoff, then the first of them to be composed brings the new scene up ([recover]).
     */
    internal var recovering: Boolean by mutableStateOf(false)
        private set

    /**
     * Device failures in a row: one on a scene that never drew a frame counts on from the last, one
     * on a scene that drew starts again at one. Compose state, so each new failure relaunches the
     * surface's recovery. Past [MAX_DEVICE_RETRIES] the entry is failed.
     */
    internal var deviceFailures: Int by mutableStateOf(0)
        private set

    init {
        // Queued in the deferred sink: the first write the scene will see once it exists.
        RiveAvatarContract.applyIdentity(sink.sink, identity)
    }

    override suspend fun load() {
        // This runs in a composition's LaunchedEffect, where any throw would fail the window - but a
        // cancelled load only means the surface that asked left, so it must not fail the entry.
        val created = runCatchingCancellable { withContext(renderer.dispatcher) { renderer.createScene() } }.getOrElse { thrown ->
            println("[mascot] scene failed to load: $thrown")
            onSceneFailure(thrown)
            null
        } ?: return
        // Back on the UI thread, where every write is made: attaching replays them in order, the
        // identity first, ahead of the first advance the frame loop queues. Every write wakes a
        // settled scene: a new value is something to animate toward.
        sink.attach(
            RiveWriteSink { write ->
                write.applyTo(created.inputSink)
                created.wake()
            },
        )
        // A replacement scene starts blank: it gets what is drawn now, not the creation-time queue.
        if (recovering) writeIdentity(shownIdentity())
        rive.load(MASCOT_MODEL)
        if (recovering) rive.applyState(director.state)
        scene = created
    }

    /**
     * The scene threw while being drawn - the browser's Rive binding, a frame's pixels, an already
     * released scene - and [RiveFrameSurface] has released it. The entry is failed, so the host
     * stops offering it and every surface of this agent draws its fallback.
     */
    internal fun markFailed() {
        if (failed) return
        scene = null
        sink.detach()
        recovering = false
        failed = true
    }

    /**
     * A scene call failed with [failure], and the scene is gone. A [RiveDeviceFailure] - the GPU, not
     * the scene - is retried with a fresh scene after a capped backoff, up to [MAX_DEVICE_RETRIES]
     * times in a row; anything else, or one failure too many, fails the entry at once.
     *
     * Internal because [FrameMascotHost] binds it as the surface's `onFailure`.
     */
    internal fun onSceneFailure(failure: Throwable) {
        if (failed) return
        val drewBeforeFailing = scene?.hasDrawn == true
        if (!failure.isDeviceFailure()) return markFailed()
        val inARow = if (drewBeforeFailing) 1 else deviceFailures + 1
        if (inARow > MAX_DEVICE_RETRIES) return markFailed()
        scene = null
        // Writes to the lost scene are dropped; the replacement is re-seeded from the entry in load.
        sink.detach()
        deviceFailures = inARow
        recovering = true
    }

    /**
     * Brings a replacement scene up once the backoff for the current run of [deviceFailures] has
     * passed. Run by a surface of this agent, so the retry lives as long as somebody shows the
     * mascot; several surfaces join the same load. Cancelled (the surface left), the entry stays
     * [recovering] for the next surface.
     */
    internal suspend fun recover() {
        delay(deviceRetryBackoff(deviceFailures))
        if (!recovering) return
        reload()
        if (scene != null) recovering = false
    }

    override fun writeIdentity(identity: MascotIdentity) = RiveAvatarContract.applyIdentity(sink.sink, identity)

    /**
     * Releases the scene without waiting for it: the close is queued on the renderer's dispatcher,
     * behind any frame already there. On desktop a close waits for an in-flight GPU readback, and
     * the UI thread must not; the dispatcher runs one task at a time in order, so releases still
     * happen in the order they were asked for.
     */
    override fun dispose() {
        val released = scene ?: return
        scene = null
        sink.detach()
        CoroutineScope(renderer.dispatcher).launch {
            runCatching { released.close() }.onFailure { println("[mascot] releasing a scene threw: $it") }
        }
    }
}

/**
 * The shared contribution of the frame pipeline to the mascot: an offscreen scene per agent,
 * rendered by [renderer] and painted by [RiveFrameSurface] as a Compose node. Desktop and the web
 * bind it with their own renderer; presence, time, gaze and sizing stay the shared
 * [com.letta.mobile.ui.mascot.MascotAvatar]'s, and nothing here is policy. Every live surface's
 * render time is held against the frame budget, and a window over it is logged ([RiveFrameBudget]).
 */
class FrameMascotHost(private val renderer: RiveFrameRenderer) : MascotHost {
    private val frameBudget = RiveFrameBudget(report = ::println)
    private val frameStats: (nativeMs: Double) -> Unit = frameBudget::record
    private val entries = MascotEntries { identity -> FrameMascotEntry(renderer, identity) }
    private val capture = FrameStillCapture(renderer)
    private var cachedStills: MascotStills? = null

    override val available: Boolean get() = renderer.available

    /** [sceneKey] is the scene's key (an agent's id, or a candidate's shape key - see MascotLive). */
    override fun entry(sceneKey: String, identity: MascotIdentity): MascotEntry? =
        if (available) entries.get(sceneKey, identity)?.takeUnless { it.failed } else null

    @Composable
    override fun Surface(entry: MascotEntry, modifier: Modifier, playing: Boolean) {
        // Nothing until the scene is up; the entry's state flips and this recomposes into it.
        val frame = entry as FrameMascotEntry
        val scene = frame.scene
        if (scene == null) {
            // A scene lost to the GPU comes back after its backoff, brought up by a surface that shows it.
            if (frame.recovering) LaunchedEffect(frame, frame.deviceFailures) { frame.recover() }
            return
        }
        RiveFrameSurface(
            scene,
            renderer.dispatcher,
            modifier,
            playing = playing,
            onFrameStats = frameStats,
            onFailure = frame::onSceneFailure,
        )
    }

    /** Captured once per identity (see [MascotStills]); none until the renderer is available. */
    override val stills: MascotStills?
        get() {
            if (!renderer.available) return null
            return cachedStills ?: MascotStills(
                assetVersion = renderer.assetVersion,
                store = renderer.stillStore,
                capture = capture::capture,
            ).also { cachedStills = it }
        }

    /**
     * Releases every live mascot's scene, then the still-capture scene: the native renderer frees
     * its shared GPU device and file cache with its last scene, so none may outlive the host. The
     * releases are queued on the renderer's dispatcher in that order and this returns at once,
     * never blocking the UI thread behind a frame's readback.
     */
    fun closeAll() {
        entries.closeAll()
        capture.close()
    }
}

/**
 * Renders identities offscreen as stills, in one scene kept for every capture: a new scene per
 * capture was a full bring-up each time, where a capture in a warm scene is a few milliseconds.
 * Each capture writes the next identity over the last and settles; the body's transition completes
 * well inside the settle. The scene is only touched on the renderer's dispatcher.
 */
internal class FrameStillCapture(private val renderer: RiveFrameRenderer) {
    private var scene: RiveFrameScene? = null

    /** Set by [close], on the renderer's dispatcher: no capture brings a scene up after it. */
    private var closed = false

    private companion object {
        /** One simulated settling frame. */
        val SETTLE_STEP = RiveFrameStep(MascotStills.FRAME_SECONDS)
    }

    /**
     * Releases the warm scene for good. Without this it outlived every mascot, so the native
     * renderer's scene count never reached zero and its shared GPU device and file cache were never
     * freed. Runs on the renderer's dispatcher like every other call on the scene - queued behind a
     * capture in flight rather than racing it - and a capture that runs after it renders nothing.
     */
    fun close() {
        CoroutineScope(renderer.dispatcher).launch {
            closed = true
            val warm = scene ?: return@launch
            scene = null
            runCatching { warm.close() }.onFailure { println("[mascot] releasing the still-capture scene threw: $it") }
        }
    }

    /**
     * [identity] as PNG: written into the capture scene, its state machine run
     * [MascotStills.SETTLE_FRAMES] simulated frames so the view-model bindings take effect, one
     * frame rendered, encoded off the render thread. Null once [close]d.
     */
    suspend fun capture(identity: MascotIdentity): ByteArray? {
        val size = MascotStills.SIZE_PX
        val image = withContext(renderer.dispatcher) {
            if (closed) return@withContext null
            runCatching {
                val warm = scene ?: renderer.createScene().also { scene = it }
                RiveAvatarContract.applyIdentity(warm.inputSink, identity)
                repeat(MascotStills.SETTLE_FRAMES) { warm.advance(SETTLE_STEP) }
                warm.renderImage(IntSize(size, size))
            }.onFailure { failure ->
                println("[mascot] still capture failed: $failure")
                // A broken scene is dropped, so the next capture starts clean.
                scene?.close()
                scene = null
            }.getOrNull()
        } ?: return null
        return withContext(Dispatchers.Default) {
            try {
                renderer.encodePng(image)
            } finally {
                image.close()
            }
        }
    }
}

/** Consecutive [RiveDeviceFailure]s a mascot survives; one more fails it until the app restarts. */
internal const val MAX_DEVICE_RETRIES = 3

/** The wait before the first retry; each further failure in a row doubles it, up to the cap. */
private const val DEVICE_RETRY_BASE_MILLIS = 250L

/** The longest wait between two retries. */
private const val DEVICE_RETRY_MAX_MILLIS = 2_000L

/** The most doublings of the base wait; keeps the shift well inside a Long. */
private const val DEVICE_RETRY_MAX_DOUBLINGS = 4

/** How long to wait before retrying after the [attempt]th device failure in a row (from 1). */
internal fun deviceRetryBackoff(attempt: Int): Long {
    val doublings = (attempt - 1).coerceIn(0, DEVICE_RETRY_MAX_DOUBLINGS)
    return (DEVICE_RETRY_BASE_MILLIS shl doublings).coerceAtMost(DEVICE_RETRY_MAX_MILLIS)
}

/**
 * An input sink that records writes until a scene exists, then replays them in order and forwards
 * everything after. Lets the runtime and director be built - and written to - before the scene has
 * been created. UI thread only: every write and the attach are made there.
 */
internal class DeferredSink {
    private var target: RiveInputSink? = null
    private val pending = ArrayList<RiveWrite>()

    /** Where the runtime writes: queued until [attach], forwarded after. */
    val sink: RiveInputSink = RiveWriteSink(::write)

    fun attach(scene: RiveInputSink) {
        pending.forEach { it.applyTo(scene) }
        pending.clear()
        target = scene
    }

    /**
     * The scene is gone: writes are dropped until the next [attach], never forwarded to a released
     * scene nor queued without bound while no scene exists. A replacement scene is re-seeded by
     * its entry instead.
     */
    fun detach() {
        pending.clear()
        target = DISCARD
    }

    private companion object {
        val DISCARD: RiveInputSink = RiveWriteSink { }
    }

    private fun write(write: RiveWrite) {
        val t = target
        if (t != null) write.applyTo(t) else pending += write
    }
}
