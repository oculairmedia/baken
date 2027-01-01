package ca.oculair.baken.ui.markdown

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.geometry.isSpecified
import ca.oculair.baken.sharedui.resources.reply_image_label
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.window.Dialog
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.reply_image_failed
import ca.oculair.baken.sharedui.resources.reply_image_missing
import ca.oculair.baken.sharedui.resources.reply_image_open
import ca.oculair.baken.sharedui.resources.reply_image_retry
import coil3.PlatformContext
import coil3.compose.LocalPlatformContext
import org.jetbrains.compose.resources.stringResource

/** A null port means this host does not automatically fetch assistant media. */
internal fun interface ReplyImageLoader {
    suspend fun load(address: String): Painter?
}

internal expect fun replyImageLoader(context: PlatformContext): ReplyImageLoader?

/** Chat hosts can enlarge an already decoded preview without fetching it again. */
internal fun interface ReplyViewer {
    @Composable
    fun Show(painter: Painter, label: String, dismiss: () -> Unit)
}

internal val LocalReplyViewer = staticCompositionLocalOf<ReplyViewer?> { null }
internal val LocalReplyLoader = staticCompositionLocalOf<ReplyImageLoader?> { null }

/** Only the unfinished text receives the host streaming cursor. */
@Composable
internal fun ReplyParts(text: String, modifier: Modifier, streaming: Boolean, render: @Composable (String, Boolean) -> Unit) {
    val label = stringResource(Res.string.reply_image_label)
    val definitions = remember(text) { if ("![" in text) markdownReferenceDefinitions(text) else null }
    val parts = remember(text, streaming, label) { replyParts(text, streaming, definitions.orEmpty(), label) }
    val context = LocalPlatformContext.current
    val loader = LocalReplyLoader.current ?: remember(context) { replyImageLoader(context) }
    Column(modifier) {
        parts.forEachIndexed { index, part ->
            when (part) {
                is ReplyPart.Body -> CompositionLocalProvider(LocalMessageReferenceDefinitions provides definitions) {
                    render(part.text, streaming && index == parts.lastIndex)
                }
                is ReplyPart.Picture -> key(part) { ReplyImage(part, loader) }
            }
        }
    }
}

internal sealed interface Preview {
    data object Loading : Preview
    data object Failed : Preview
    data object Unavailable : Preview
    class Shown(val painter: Painter) : Preview
}

/** A failed attempt never exposes transport details to the user. */
internal suspend fun ReplyPart.Picture.preview(loader: ReplyImageLoader?): Preview {
    if (loader == null || kind == ReplyAddress.Unavailable) return Preview.Unavailable
    return loader.load(address)?.let { Preview.Shown(it) } ?: Preview.Failed
}

/** One effect per attempt. Only the loaded image reserves preview space. */
@Composable
internal fun ReplyImage(picture: ReplyPart.Picture, loader: ReplyImageLoader?) {
    var attempt by remember(picture) { mutableIntStateOf(0) }
    val state by produceState<Preview>(Preview.Loading, picture, loader, attempt) {
        value = Preview.Loading
        value = picture.preview(loader)
    }
    val label = picture.alt.takeIf { it.isNotBlank() } ?: stringResource(Res.string.reply_image_label)
    when (val preview = state) {
        Preview.Loading -> Column(Modifier.fillMaxWidth()) {
            Text(label, maxLines = 1)
            LinearProgressIndicator()
        }
        is Preview.Shown -> ImagePreview(preview.painter, label)
        else -> ImageNotice(picture.copy(alt = label), preview == Preview.Failed) { attempt++ }
    }
}

@Composable
private fun ImagePreview(painter: Painter, alt: String) {
    var enlarged by remember { mutableStateOf(false) }
    val size = painter.intrinsicSize
    val bounds = if (size.isSpecified && !size.isEmpty()) {
        Modifier.heightIn(max = ReplyImageDimens.maximumHeight)
    } else {
        Modifier.fillMaxWidth().height(ReplyImageDimens.unknownHeight)
    }
    Image(painter, alt, bounds.clickable(role = Role.Button) { enlarged = true }, contentScale = ContentScale.Inside)
    if (enlarged) {
        val viewer = LocalReplyViewer.current
        if (viewer != null) viewer.Show(painter, alt) { enlarged = false }
        else Dialog(onDismissRequest = { enlarged = false }) {
            Image(painter, alt, Modifier.fillMaxWidth().clickable(role = Role.Button) { enlarged = false })
        }
    }
}

@Composable
private fun ImageNotice(picture: ReplyPart.Picture, failed: Boolean, retry: () -> Unit) {
    val handler = LocalUriHandler.current
    val reason = if (failed) Res.string.reply_image_failed else Res.string.reply_image_missing
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(picture.alt, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(stringResource(reason), maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        picture.link?.let { url ->
            TextButton(onClick = { runCatching { handler.openUri(url) } }) { Text(stringResource(Res.string.reply_image_open)) }
            if (failed) TextButton(onClick = retry) { Text(stringResource(Res.string.reply_image_retry)) }
        }
    }
}
