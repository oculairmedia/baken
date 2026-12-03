package com.letta.mobile.desktop.probes

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import com.letta.mobile.desktop.security.DesktopSecretVaults
import dev.nucleusframework.core.runtime.Platform
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.Transferable
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import javax.imageio.ImageIO

/** One native path's outcome: [detail] is what it read, or why it failed. */
data class DesktopNativeProbeResult(val name: String, val passed: Boolean, val detail: String)

/**
 * Exercises, once, every path where the desktop app leaves Kotlin for native code that a user
 * action reaches but no screen does: the clipboard text fields paste from, DPAPI that saves the
 * backend token, the touch keyboard's WinRT pane, the quick query's foreground window title and
 * ImageIO for pasted images. The GraalVM native image only reaches them if its reachability
 * metadata covers them, and a page walk never touches them, so tracing runs these too and the
 * native smoke fails when one does not pass. Probes of the app's own window-level bindings (the
 * touch keyboard, the quick query) come in from the caller, so this package depends on neither.
 *
 * Unattended launches only: [PROPERTY] names the report file. The clipboard probe leaves its token
 * on the clipboard, which the smoke reads back with the OS's own tools.
 */
object DesktopNativeProbes {
    const val PROPERTY: String = "letta.desktop.probeFile"

    /** The report file the launch asked for, or null when this is not a probing launch. */
    fun requestedReport(value: String? = System.getProperty(PROPERTY)): File? = value?.takeIf(String::isNotBlank)?.let(::File)

    /**
     * Runs every probe for this platform, then [extra] (name to probe, each returning what it read).
     * [clipboard] is the composition's, the one text fields paste from.
     */
    suspend fun runAll(clipboard: Clipboard, extra: Map<String, suspend () -> String> = emptyMap()): List<DesktopNativeProbeResult> =
        buildList {
            add(probe("clipboard-text") { clipboardRoundTrip(clipboard) })
            add(probe("secret-vault") { vaultRoundTrip() })
            add(probe("imageio-png") { pngRoundTrip() })
            if (Platform.Current == Platform.Windows) add(probe("awt-clipboard-flavors") { awtClipboardFlavors() })
            DesktopBindingProbes.all().forEach { (name, block) -> add(probe(name, block)) }
            extra.forEach { (name, block) -> add(probe(name, block)) }
        }

    /** Writes `pass|fail <name> <detail>` per probe, then `done`, so a reader knows the run finished. */
    fun report(file: File, results: List<DesktopNativeProbeResult>) {
        file.parentFile?.mkdirs()
        val lines = results.map { "${if (it.passed) "pass" else "fail"} ${it.name} ${it.detail.lineSequence().first()}" }
        file.writeText((lines + "done").joinToString("\n", postfix = "\n"))
    }

    internal suspend fun probe(name: String, block: suspend () -> String): DesktopNativeProbeResult =
        runCatching { block() }.fold(
            { DesktopNativeProbeResult(name, passed = true, detail = it) },
            { DesktopNativeProbeResult(name, passed = false, detail = failure(it)) },
        )

    /** The error and its root cause, where a missing registration usually names itself. */
    private fun failure(error: Throwable): String {
        val root = generateSequence(error) { it.cause }.last()
        val head = "${error::class.qualifiedName}: ${error.message}"
        return if (root === error) head else "$head; root ${root::class.qualifiedName}: ${root.message}"
    }

    /**
     * Reads what is there first (the smoke puts a known string there and compares digests), then
     * writes a token and reads it back, as copy and paste do.
     */
    @OptIn(ExperimentalComposeUiApi::class)
    internal suspend fun clipboardRoundTrip(clipboard: Clipboard): String {
        val before = clipboard.readString()
        val token = "letta-native-probe-${UUID.randomUUID()}"
        clipboard.setClipEntry(ClipEntry(StringSelection(token)))
        val after = clipboard.readString()
        check(after == token) { "wrote $token, read back ${sha256(after)}" }
        return "read ${sha256(before)} wrote $token"
    }

    /**
     * What a report says about clipboard text it did not write: a digest, never the text, since a
     * user's clipboard holds passwords and sign-in links. `none` when there was no text.
     */
    internal fun sha256(text: String?): String = text?.let {
        "sha256:" + MessageDigest.getInstance("SHA-256").digest(it.encodeToByteArray()).joinToString("") { b -> "%02x".format(b) }
    } ?: "none"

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
