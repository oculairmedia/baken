package com.letta.mobile.ui.chat.surface.timeline.rows

import com.letta.mobile.ui.theme.ChatRowInsetShape
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import coil3.compose.AsyncImage
import com.letta.mobile.data.attachment.ImageUnavailableReason
import androidx.compose.runtime.Stable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.isSpecified
import com.letta.mobile.data.media.UiMediaAttachment
import com.letta.mobile.sharedui.resources.Res
import com.letta.mobile.sharedui.resources.rows_attached_image
import com.letta.mobile.sharedui.resources.rows_image_not_loaded
import com.letta.mobile.sharedui.resources.rows_image_missing
import com.letta.mobile.sharedui.resources.rows_image_invalid
import com.letta.mobile.sharedui.resources.rows_image_load_failed
import com.letta.mobile.sharedui.resources.rows_image_too_large
import com.letta.mobile.sharedui.resources.rows_image_unsupported
import com.letta.mobile.sharedui.resources.rows_more_count
import com.letta.mobile.ui.components.foundation.LettaImageCarousel
import com.letta.mobile.ui.chat.surface.rememberDecodedImageResult
import com.letta.mobile.ui.chat.surface.rememberDecodedImage
import com.letta.mobile.ui.chat.surface.touchStyle
import com.letta.mobile.ui.theme.ChatRowDimens
import com.letta.mobile.ui.theme.LettaDimens
import kotlinx.collections.immutable.ImmutableList
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt
import com.letta.mobile.ui.components.foundation.lettaInlineTarget
import com.letta.mobile.ui.components.foundation.lettaClickable

/**
 * Decodes a base64 attachment once per payload. Null for an empty (stored-pointer) or
 * undecodable payload, so a bad image costs its cell, not the row.
 */
@Composable
internal fun rememberAttachmentBitmap(attachment: UiMediaAttachment): ImageBitmap? =
    rememberDecodedImage(attachment.base64)

/** Tap target for an image inside a row: opens the page's viewer on [index] of [images]. */
@Stable
internal class ImageTap(
    val images: ImmutableList<UiMediaAttachment>,
    val onTap: (images: List<UiMediaAttachment>, index: Int) -> Unit,
) {
    fun open(index: Int) = onTap(images, index)
}

/**
 * A message's images, however many: one image sits in a bounded box ([ChatSingleImage]); several
 * share one swipeable carousel with every image reachable ([ChatImageCarousel]). Each opens the
 * page's single viewer at its own index.
 */
@Composable
internal fun ChatImageAttachments(
    tap: ImageTap,
    modifier: Modifier = Modifier,
) {
    when (tap.images.size) {
        0 -> Unit
        1 -> ChatSingleImage(tap, modifier)
        else -> ChatImageCarousel(tap, modifier)
    }
}

/** One image, fitted whole inside [ChatRowDimens.imageSingleMaxHeight] (and a width cap on a pointer host). */
@Composable
private fun ChatSingleImage(tap: ImageTap, modifier: Modifier) {
    Box(modifier = modifier.testTag(ChatRowTestTags.IMAGE_GRID)) {
        ChatAttachmentImage(
            attachment = tap.images.first(),
            modifier = Modifier.imageTapTarget(tap, 0),
        )
    }
}

/** Several images as one snapping strip of bounded cells: no image is dropped, a pointer gets arrows. */
@Composable
private fun ChatImageCarousel(tap: ImageTap, modifier: Modifier) {
    LettaImageCarousel(
        count = tap.images.size,
        itemWidth = ChatRowDimens.carouselItemWidth,
        itemHeight = ChatRowDimens.carouselItemHeight,
        modifier = modifier.testTag(ChatRowTestTags.IMAGE_GRID),
        showArrows = !touchStyle(),
    ) { index ->
        ChatAttachmentImage(
            attachment = tap.images[index],
            fixedCell = true,
            modifier = Modifier.fillMaxSize().imageTapTarget(tap, index),
        )
    }
}

/** The image cell's tap: opens the viewer on [index], named for a screen reader and tagged for tests. */
@Composable
private fun Modifier.imageTapTarget(tap: ImageTap, index: Int): Modifier {
    val openLabel = stringResource(Res.string.rows_attached_image)
    return testTag(ChatRowTestTags.IMAGE_ITEM + index).lettaClickable(
        role = Role.Image,
        onClickLabel = openLabel,
        target = lettaInlineTarget(attachmentShape()),
        onClick = { tap.open(index) },
    )
}

/**
 * Compact thumbnails for the pinned prompt card, where a full carousel would blow the fold out. Images
 * past [ChatRowDimens.stripMaxImages] are not hidden silently: a "+N" says how many more there are.
 */
@Composable
internal fun ChatImageThumbnailStrip(
    tap: ImageTap,
    modifier: Modifier = Modifier,
) {
    val images = tap.images
    if (images.isEmpty()) return
    val openLabel = stringResource(Res.string.rows_attached_image)
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        images.take(ChatRowDimens.stripMaxImages).forEachIndexed { index, attachment ->
            ChatAttachmentImage(
                attachment = attachment,
                fixedCell = true,
                modifier = Modifier
                    .size(width = ChatRowDimens.thumbnailWidth, height = ChatRowDimens.thumbnailHeight)
                    .lettaClickable(
                        role = Role.Image,
                        onClickLabel = openLabel,
                        target = lettaInlineTarget(attachmentShape()),
                        onClick = { tap.open(index) },
                    ),
            )
        }
        val hidden = images.size - ChatRowDimens.stripMaxImages
        if (hidden > 0) {
            Text(
                text = stringResource(Res.string.rows_more_count, hidden),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** An attachment cell's shape (Touch: the legacy inset cell; pointer: the outlined card), its press clipped to it too. */
@Composable
internal fun attachmentShape(): Shape = if (touchStyle()) ChatRowInsetShape else MaterialTheme.shapes.medium

@Composable
internal fun ChatAttachmentImage(
    attachment: UiMediaAttachment,
    modifier: Modifier = Modifier,
    fixedCell: Boolean = false,
) {
    val decoded = rememberDecodedImageResult(attachment.base64)
    val bitmap = decoded?.getOrNull()
    // Unknown aspect (loading, failure or stored pointer) keeps the 220dp placeholder. A fixed cell
    // (the carousel's, the thumbnail strip's) is sized by its caller, so it adds no size of its own.
    val widthCap = if (touchStyle()) Dp.Unspecified else ChatRowDimens.imageSingleMaxWidth
    val size = when {
        fixedCell -> Modifier
        bitmap == null -> Modifier.widthIn(max = widthCap).fillMaxWidth().height(ChatRowDimens.imageSingleHeight)
        else -> Modifier.attachmentFitSize(bitmap, widthCap)
    }
    Surface(
        modifier = modifier.then(size),
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = attachmentShape(),
    ) {
        if (attachment.url != null) {
            ChatRemoteImage(attachment, Modifier.fillMaxSize())
        } else if (bitmap != null) {
            Image(
                bitmap = bitmap,
                // The only cue that an image is attached: unnamed, it is invisible to a
                // screen reader rather than decorative.
                contentDescription = stringResource(Res.string.rows_attached_image),
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit,
            )
        } else {
            val unavailable = attachment.unavailableReason
            val reason = when {
                unavailable != null -> imageFailureResource(unavailable)
                attachment.storedByteSize != null -> Res.string.rows_image_not_loaded
                attachment.base64.isBlank() -> imageFailureResource(ImageUnavailableReason.Missing)
                decoded?.isFailure == true -> imageFailureResource(ImageUnavailableReason.Invalid)
                else -> null
            }
            if (reason != null) Box(contentAlignment = Alignment.Center) {
                Text(
                    text = stringResource(reason),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(LettaDimens.Space.xs),
                )
            }
        }
    }
}

/**
 * A single image fits whole inside a box (the available width, capped at [widthCap] when specified, by
 * [ChatRowDimens.imageSingleMaxHeight]) at its own aspect, landscape or portrait, and is never scaled
 * past its pixel size. A very wide image still keeps a visible, tappable strip.
 */
private fun Modifier.attachmentFitSize(bitmap: ImageBitmap, widthCap: Dp): Modifier = layout { measurable, constraints ->
    val boxWidth = if (widthCap.isSpecified) minOf(constraints.maxWidth, widthCap.roundToPx()) else constraints.maxWidth
    val boxHeight = ChatRowDimens.imageSingleMaxHeight.roundToPx()
    val scale = minOf(1f, boxWidth.toFloat() / bitmap.width, boxHeight.toFloat() / bitmap.height)
    val width = constraints.constrainWidth((bitmap.width * scale).roundToInt().coerceAtLeast(1))
    val height = constraints.constrainHeight(
        maxOf((bitmap.height * scale).roundToInt(), LettaDimens.Control.minTouchTarget.roundToPx()),
    )
    val placeable = measurable.measure(Constraints.fixed(width, height))
    layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
}

/** Shared thumbnail/viewer path for HTTP sources supported by the host's Coil loader. */
@Composable
internal fun ChatRemoteImage(attachment: UiMediaAttachment, modifier: Modifier = Modifier) {
    var failed by remember(attachment.url) { mutableStateOf(false) }
    Box(modifier, contentAlignment = Alignment.Center) {
        AsyncImage(
            model = attachment.url,
            contentDescription = stringResource(Res.string.rows_attached_image),
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize(),
            onError = { failed = true },
            onSuccess = { failed = false },
        )
        if (failed) Text(
            text = stringResource(Res.string.rows_image_load_failed),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(LettaDimens.Space.xs),
        )
    }
}

private fun imageFailureResource(reason: ImageUnavailableReason) = when (reason) {
    ImageUnavailableReason.Missing -> Res.string.rows_image_missing
    ImageUnavailableReason.Invalid -> Res.string.rows_image_invalid
    ImageUnavailableReason.TooLarge -> Res.string.rows_image_too_large
    ImageUnavailableReason.UnsupportedSource -> Res.string.rows_image_unsupported
}
