package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import ca.oculair.baken.data.model.MessageContentPart
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.composer_close
import ca.oculair.baken.sharedui.resources.composer_preview_attachment
import ca.oculair.baken.sharedui.resources.composer_remove_attachment
import ca.oculair.baken.ui.components.foundation.LettaImageCarousel
import ca.oculair.baken.ui.chat.surface.touchStyle
import ca.oculair.baken.ui.icons.LettaIcons
import ca.oculair.baken.ui.chat.surface.rememberDecodedImage
import ca.oculair.baken.ui.theme.ChatComposerDimens
import ca.oculair.baken.ui.theme.LettaDimens
import kotlin.io.encoding.ExperimentalEncodingApi
import org.jetbrains.compose.resources.stringResource

/**
 * The images staged on the draft: a swipeable carousel of bounded previews, each with a remove badge;
 * every staged image is reachable, and tapping one previews it.
 * Lifted from Android's AttachmentStrip / AttachmentThumbnail / AttachmentPreviewDialog (the
 * desktop chip showed a glyph-sized image, which this replaces on both platforms).
 */
@Composable
internal fun ComposerAttachmentStrip(
    attachments: List<MessageContentPart.Image>,
    onRemove: (Int) -> Unit,
    imageAlignment: Alignment = Alignment.Center,
) {
    if (attachments.isEmpty()) return
    var preview by remember { mutableStateOf<MessageContentPart.Image?>(null) }
    LettaImageCarousel(
        count = attachments.size,
        itemWidth = ChatComposerDimens.attachmentItemWidth,
        itemHeight = ChatComposerDimens.attachmentItemHeight,
        modifier = Modifier.fillMaxWidth().testTag(ComposerTestTags.ATTACHMENTS),
        showArrows = !touchStyle(),
        key = { index -> "$index-${attachments[index].base64.hashCode()}" },
    ) { index ->
        val image = attachments[index]
        AttachmentThumbnail(image, imageAlignment, onPreview = { preview = image }, onRemove = { onRemove(index) })
    }
    preview?.let { image -> AttachmentPreviewDialog(image = image, onDismiss = { preview = null }) }
}

@Composable
private fun AttachmentThumbnail(
    image: MessageContentPart.Image,
    imageAlignment: Alignment,
    onPreview: () -> Unit,
    onRemove: () -> Unit,
) {
    val bitmap = rememberAttachmentBitmap(image.base64)
    Box(modifier = Modifier.fillMaxSize()) {
        Surface(
            onClick = onPreview,
            modifier = Modifier.fillMaxSize(),
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.surfaceVariant,
        ) {
            AttachmentImage(bitmap, imageAlignment)
        }
        Surface(
            modifier = Modifier.align(Alignment.TopEnd).padding(LettaDimens.Space.xs)
                .size(LettaDimens.Control.iconButtonSm).clip(CircleShape),
            color = MaterialTheme.colorScheme.errorContainer,
            shape = CircleShape,
        ) {
            IconButton(onClick = onRemove, modifier = Modifier.size(LettaDimens.Control.iconButtonSm)) {
                Icon(
                    imageVector = LettaIcons.Close,
                    contentDescription = stringResource(Res.string.composer_remove_attachment),
                    modifier = Modifier.size(LettaDimens.Control.iconSm),
                )
            }
        }
    }
}

@Composable
private fun AttachmentImage(bitmap: ImageBitmap?, alignment: Alignment = Alignment.Center) {
    if (bitmap == null) {
        Box(modifier = Modifier.fillMaxSize())
        return
    }
    Image(
        bitmap = bitmap,
        contentDescription = stringResource(Res.string.composer_preview_attachment),
        modifier = Modifier.fillMaxSize(),
        contentScale = ContentScale.Fit,
        alignment = alignment,
    )
}

@Composable
private fun AttachmentPreviewDialog(image: MessageContentPart.Image, onDismiss: () -> Unit) {
    val bitmap = rememberAttachmentBitmap(image.base64)
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.scrim.copy(alpha = ChatComposerDimens.previewScrimAlpha))
                .padding(LettaDimens.Space.xl),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                modifier = Modifier.fillMaxSize(),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                AttachmentImage(bitmap)
            }
            IconButton(onClick = onDismiss, modifier = Modifier.align(Alignment.TopEnd).padding(LettaDimens.Space.sm)) {
                Icon(
                    imageVector = LettaIcons.Close,
                    contentDescription = stringResource(Res.string.composer_close),
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

@OptIn(ExperimentalEncodingApi::class)
@Composable
private fun rememberAttachmentBitmap(base64: String): ImageBitmap? = rememberDecodedImage(base64)
