package ca.oculair.baken.desktop.probes

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import ca.oculair.baken.core.ffi.PeerAddress
import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.core.ffi.peerAddressFromString
import ca.oculair.baken.core.ffi.peerAddressToString
import ca.oculair.baken.data.node.core.CoreSliceLaunch
import ca.oculair.baken.data.smoke.NativeProbeRun
import ca.oculair.baken.data.voice.audio.opus.LiveOpusCodec
import ca.oculair.baken.data.smoke.NativeProbeSet
import ca.oculair.baken.desktop.security.DesktopSecretVaults
import ca.oculair.baken.ui.canvas.probeOpaqueAttachment
import dev.nucleusframework.core.runtime.Platform
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.Transferable
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.UUID
import javax.imageio.ImageIO
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The desktop's probes of the native paths a user action reaches but no screen does: the clipboard
 * text fields paste from, the OS vault that saves the backend token, ImageIO for pasted images and,
 * on Windows, the AWT clipboard flavors the image paste checks. Probes of the app's own window-level
 * bindings (the touch keyboard, the quick query) come in from the caller, so this package depends on
 * neither. The clipboard probe leaves its token on the clipboard, which the smoke reads back with the
 * OS's own tools. [clipboard] is the composition's, the one text fields paste from. A live call's
 * Opus codec is libopus over JNI, extracted from the packaged jar: the probe encodes and decodes one block.
 */
internal class DesktopNativeProbes(private val clipboard: Clipboard) : NativeProbeSet {
    override fun probes(): Map<String, suspend () -> String> = buildMap {
        put("clipboard-text", suspend { clipboardRoundTrip() })
        put("secret-vault", suspend { vaultRoundTrip() })
        put("imageio-png", suspend { pngRoundTrip() })
        put("attachment-jpeg", suspend {
            val rgb = BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB)
            val png = ByteArrayOutputStream().also { check(ImageIO.write(rgb, "png", it)) }
            probeOpaqueAttachment(png.toByteArray())
        })
        put("baken-core-identity", ::coreIdentity)
        put("parakeet-library", suspend { ca.oculair.baken.data.voice.plugin.probeDesktopParakeet() })
        put("speaking-library", suspend {
            val root = java.io.File(checkNotNull(System.getProperty("compose.application.resources.dir")))
            for (name in listOf("neutts", "neutts_bridge")) {
                System.load(root.resolve(System.mapLibraryName(name)).absolutePath)
            }
            "loaded"
        })
        put("speech-library", suspend {
            ca.oculair.baken.data.voice.plugin.loadDesktopSpeech()
            "loaded"
        })
        put("live-call-opus", suspend { opusRoundTrip() })
        if (Platform.Current == Platform.Windows) put("awt-clipboard-flavors", suspend { awtClipboardFlavors() })
    }

    /**
     * Reads what is there first (the smoke puts a known string there and compares digests), then
     * writes a token and reads it back, as copy and paste do.
     */
    @OptIn(ExperimentalComposeUiApi::class)
    internal suspend fun clipboardRoundTrip(): String {
        val before = clipboard.readString()
        val token = "letta-native-probe-${UUID.randomUUID()}"
        clipboard.setClipEntry(ClipEntry(StringSelection(token)))
        val after = clipboard.readString()
        check(after == token) { "wrote $token, read back ${NativeProbeRun.digest(after)}" }
        return "read ${NativeProbeRun.digest(before)} wrote $token"
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private suspend fun Clipboard.readString(): String? {
        val clip = getClipEntry()?.nativeClipEntry as? Transferable ?: return null
        clip.transferDataFlavors
        return clip.takeIf { it.isDataFlavorSupported(DataFlavor.stringFlavor) }?.getTransferData(DataFlavor.stringFlavor) as? String
    }

    /** The image ingress' Ctrl+V check and the pairing link copy go to the AWT clipboard directly. */
    private fun awtClipboardFlavors(): String {
        val system = Toolkit.getDefaultToolkit().systemClipboard
        val contents = checkNotNull(system.getContents(null)) { "no clipboard contents" }
        val image = contents.isDataFlavorSupported(DataFlavor.imageFlavor)
        val files = contents.isDataFlavorSupported(DataFlavor.javaFileListFlavor)
        val text = system.getData(DataFlavor.stringFlavor) as? String
        return "image $image files $files text ${text?.length ?: 0} chars"
    }

    /**
     * Exercises the packaged UniFFI direct mapping, including RustBuffer and callback vtable registration,
     * and a record crossing both ways (the peer address text form).
     */
    private suspend fun coreIdentity(): String = withContext(Dispatchers.IO) {
        val library = checkNotNull(CoreSliceLaunch.fromSystem().library) { "packaged baken_core is missing" }
        System.setProperty("uniffi.component.baken_core.libraryOverride", library.absolutePath)
        val nodeId = nodeIdOfSecretKey(ByteArray(32))
        check(nodeId == ZERO_SEED_NODE_ID) { "baken_core returned an unexpected node id for the probe vector" }
        val address = PeerAddress(nodeId, listOf("127.0.0.1:4433"), null)
        check(peerAddressFromString(peerAddressToString(address)) == address) { "the peer address text did not round-trip" }
        "known Ed25519 public key, peer address text round-trips"
    }

    private companion object {
        const val LIVE_CALL_RATE = 24_000
        const val LIVE_CALL_BLOCK_MS = 80
        const val MILLIS_PER_SECOND = 1_000
        const val TONE_PERIOD = 48
        const val TONE_STEP = 400
        const val ZERO_SEED_NODE_ID = "3b6a27bcceb6a42d62a3a8d02a6f0d73653215771de243a63ac048a18b59da29"
    }

    /** The OS vault the settings store saves secrets through, against a throwaway state directory. */
    private fun vaultRoundTrip(): String {
        val directory = Files.createTempDirectory("letta-vault-probe")
        try {
            val vault = DesktopSecretVaults.forCurrentOs(directory)
            val plaintext = "letta-vault-probe".encodeToByteArray()
            val restored = vault.unprotect(vault.protect(plaintext))
            check(restored.contentEquals(plaintext)) { "the vault did not round-trip" }
            return vault::class.simpleName.orEmpty()
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    /** One live-call block through the packaged libopus: encode, then decode the stream it wrote. */
    private fun opusRoundTrip(): String {
        val encoder = LiveOpusCodec.newEncoder(LIVE_CALL_RATE, LIVE_CALL_BLOCK_MS)
        val decoder = LiveOpusCodec.newDecoder(LIVE_CALL_RATE)
        try {
            val block = ShortArray(LIVE_CALL_RATE * LIVE_CALL_BLOCK_MS / MILLIS_PER_SECOND) { (it % TONE_PERIOD * TONE_STEP).toShort() }
            val stream = encoder.encode(block) + encoder.finish()
            val decoded = decoder.decode(stream).size + decoder.finish().size
            check(decoded == block.size) { "decoded $decoded of ${block.size} samples" }
            return "${stream.size} bytes, $decoded samples"
        } finally {
            decoder.close()
            encoder.close()
        }
    }

    /** Pasted images are redrawn into a buffer and encoded as PNG before they become attachments. */
    private fun pngRoundTrip(): String {
        val source = BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB)
        val drawn = BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB)
        drawn.createGraphics().run { drawImage(source, 0, 0, null); dispose() }
        val bytes = ByteArrayOutputStream().also { check(ImageIO.write(drawn, "png", it)) { "no PNG writer" } }.toByteArray()
        val decoded: BufferedImage = checkNotNull(ImageIO.read(ByteArrayInputStream(bytes))) { "no PNG reader" }
        return "${bytes.size} bytes ${decoded.width}x${decoded.height}"
    }
}
