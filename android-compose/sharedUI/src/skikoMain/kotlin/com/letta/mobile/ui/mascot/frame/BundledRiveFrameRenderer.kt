package com.letta.mobile.ui.mascot.frame

/**
 * A [RiveFrameRenderer] over a mascot file bundled with the app and a runtime that loads it in
 * place (desktop's native bridge): the file is read once, on first use; the renderer is
 * [available] only with both the runtime and the file; and a scene whose load fails is closed
 * rather than leaked. A platform supplies the OS binding alone: reading the bytes, whether its
 * runtime came up, fingerprinting the file, and opening and loading one scene.
 */
abstract class BundledRiveFrameRenderer<S : RiveFrameScene>(readMascot: () -> ByteArray?) : RiveFrameRenderer {
    private val mascotBytes: ByteArray? by lazy(readMascot)

    /** Whether the platform's runtime (its native library, its GPU context) came up. */
    protected abstract val runtimeAvailable: Boolean

    override val available: Boolean get() = runtimeAvailable && mascotBytes != null

    override val assetVersion: String by lazy { fingerprint(checkNotNull(mascotBytes)) }

    /** A short, stable fingerprint of the mascot file: a new file means new stills. */
    protected abstract fun fingerprint(bytes: ByteArray): String

    /** A new, empty scene on the platform's runtime. */
    protected abstract fun openScene(): S

    /** Loads the mascot file into [scene], binding its state machine and view model; throws on failure. */
    protected abstract fun loadMascot(scene: S, bytes: ByteArray)

    override fun createScene(): RiveFrameScene {
        val bytes = checkNotNull(mascotBytes) { "the bundled mascot file is missing" }
        val scene = openScene()
        // A scene that failed after creation is released, not leaked.
        runCatching { loadMascot(scene, bytes) }.onFailure { scene.close() }.getOrThrow()
        return scene
    }
}
