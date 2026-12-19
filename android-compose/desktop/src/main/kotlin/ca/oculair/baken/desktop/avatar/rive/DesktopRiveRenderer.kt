package ca.oculair.baken.desktop.avatar.rive

import ca.oculair.baken.avatar.rive.RiveAvatarContract
import ca.oculair.baken.ui.mascot.MascotHost
import ca.oculair.baken.ui.mascot.MascotStillStore
import ca.oculair.baken.ui.mascot.frame.BundledRiveFrameRenderer
import ca.oculair.baken.ui.mascot.frame.FrameMascotHost
import kotlinx.coroutines.CoroutineDispatcher
import org.jetbrains.skia.Image

/**
 * Desktop's binding of the shared frame pipeline: the native bridge (rive-runtime on D3D11 or
 * EGL/OpenGL) and the shipped `mascot.riv`, the same bytes Android bundles, as a JVM resource.
 */
internal object DesktopRiveRenderer : BundledRiveFrameRenderer<RiveDesktopScene>(
    { RiveAvatarContract::class.java.getResourceAsStream("/mascot/mascot.riv")?.use { it.readBytes() } },
) {
    override val runtimeAvailable: Boolean get() = RiveBridgeNative.AVAILABLE
    override val dispatcher: CoroutineDispatcher get() = RiveThread.dispatcher
    override val stillStore: MascotStillStore by lazy { DesktopMascotStillStore() }
    override fun fingerprint(bytes: ByteArray): String = mascotAssetVersion(bytes)
    override fun openScene(): RiveDesktopScene = RiveDesktopScene.create()
    override fun loadMascot(scene: RiveDesktopScene, bytes: ByteArray) = scene.load(bytes, MASCOT_SCENE_TARGET)
    override fun encodePng(image: Image): ByteArray? = pngOfImage(image)

    /** Queued on the render thread behind its frame work, in order; never waited for. */
    override fun post(release: () -> Unit) = RiveThread.post(release)

    /**
     * The mascot's state machine, named as the web and Android name it: left unnamed, the bridge
     * falls back to the file's first machine without a word.
     */
    internal val MASCOT_SCENE_TARGET = RiveSceneTarget(stateMachine = RiveAvatarContract.STATE_MACHINE)
}

/** Every live mascot on desktop: the shared frame pipeline over the native bridge. */
val DesktopMascotHost: MascotHost = FrameMascotHost(DesktopRiveRenderer)
