package ca.oculair.baken.desktop.chat

import ca.oculair.baken.data.attachment.AttachmentLimits
import ca.oculair.baken.data.model.MessageContentPart
import ca.oculair.baken.ui.chat.surface.composer.encodeAttachment
import ca.oculair.baken.ui.chat.surface.composer.readImageSource
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Desktop paste/drop still reads AWT images; encoding is the shared composer path
 * (letta-mobile-k5nbq.7) so Android paste and the picker share the same downscale and byte cap.
 * Null when not an image. A dropped or pasted file is refused by its size before it is read, and read capped, at the shared
 * ImageIngressPolicy.MAX_SOURCE_BYTES.
 */
class DesktopImageAttachmentLoader(
    private val limits: AttachmentLimits = AttachmentLimits.Default,
) {
    suspend fun load(path: Path): MessageContentPart.Image? = withContext(Dispatchers.IO) {
        encode(Files.newInputStream(path).use { readImageSource(knownSize = Files.size(path), read = it::read) })
    }

    suspend fun load(image: BufferedImage): MessageContentPart.Image? = withContext(Dispatchers.IO) {
        val bytes = ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
        encode(bytes)
    }

    /** Null when the bytes are not an image the platform decodes. */
    private fun encode(bytes: ByteArray): MessageContentPart.Image? = encodeAttachment(bytes, limits)
}
