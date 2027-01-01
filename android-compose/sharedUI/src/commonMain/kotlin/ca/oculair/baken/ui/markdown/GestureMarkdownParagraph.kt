package ca.oculair.baken.ui.markdown

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import ca.oculair.baken.ui.text.SeparateRootSelection
import com.mikepenz.markdown.annotator.AnnotatorSettings
import com.mikepenz.markdown.annotator.annotatorSettings
import com.mikepenz.markdown.annotator.buildMarkdownAnnotatedString
import com.mikepenz.markdown.compose.elements.MarkdownText
import com.mikepenz.markdown.compose.components.MarkdownComponentModel

@Composable
internal fun GestureMarkdownParagraph(model: MarkdownComponentModel, background: ((String) -> Unit)?) {
    val title = model.node.children.firstOrNull {
        it.type == MarkdownTokenTypes.ATX_CONTENT || it.type == MarkdownTokenTypes.SETEXT_CONTENT
    }
    val style = model.blockStyle()
    val role = if (title == null) Modifier else Modifier.semantics { heading() }
    val settings = annotatorSettings()
    val text = buildAnnotatedString {
        pushStyle(style.toSpanStyle())
        buildMarkdownAnnotatedString(content = model.content, node = title ?: model.node, annotatorSettings = settings)
        pop()
    }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    var menuUrl by remember { mutableStateOf<String?>(null) }
    Box {
        MarkdownText(
            content = text,
            node = model.node,
            style = style,
            sourceContent = model.content,
            onTextLayout = { result, _ -> layout = result },
            modifier = role.speechInk(text.text, model.content.take(model.node.startOffset)) { layout }.pointerInput(background) {
                if (background == null) return@pointerInput
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.firstOrNull()
                        val url = change?.let { event.backgroundUrl(layout, it.position, text, settings) }
                        if (url != null) {
                            change.consume()
                            if (event.buttons.isSecondaryPressed) menuUrl = url else background(url)
                        }
                    }
                }
            },
        )
        val url = menuUrl
        DropdownMenu(expanded = url != null, onDismissRequest = { menuUrl = null }) {
            // The menu is its own layout root, inside the reply's SelectionContainer: its label must not join it.
            SeparateRootSelection {
                DropdownMenuItem(text = { Text("Open in new tab") }, onClick = {
                    menuUrl = null
                    if (url != null) background?.invoke(url)
                })
            }
        }
    }
}

private fun TextLayoutResult.linkAt(point: Offset, text: AnnotatedString): String? {
    val offset = getOffsetForPosition(point)
    // Text hit testing returns a caret, which can sit after the glyph under the pointer.
    val glyph = listOf(offset, offset - 1).firstOrNull {
        it in layoutInput.text.indices && getBoundingBox(it).contains(point)
    } ?: return null
    val link = text.getLinkAnnotations(glyph, glyph + 1).firstOrNull()?.item as? LinkAnnotation.Url
    return link?.url
}

private fun PointerEvent.backgroundUrl(
    layout: TextLayoutResult?, point: Offset, text: AnnotatedString, settings: AnnotatorSettings,
): String? {
    if (!opensBackgroundLink()) return null
    val annotation = layout?.linkAt(point, text) ?: return null
    val url = settings.referenceLinkHandler?.find(annotation)?.ifEmpty { annotation } ?: annotation
    return url.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
}

private fun PointerEvent.opensBackgroundLink(): Boolean {
    if (type != PointerEventType.Press) return false
    val modified = buttons.isPrimaryPressed && (keyboardModifiers.isCtrlPressed || keyboardModifiers.isMetaPressed)
    return buttons.isSecondaryPressed || modified
}

private fun MarkdownComponentModel.blockStyle() = when (node.type) {
    MarkdownElementTypes.ATX_1, MarkdownElementTypes.SETEXT_1 -> typography.h1
    MarkdownElementTypes.ATX_2, MarkdownElementTypes.SETEXT_2 -> typography.h2
    MarkdownElementTypes.ATX_3 -> typography.h3
    MarkdownElementTypes.ATX_4 -> typography.h4
    MarkdownElementTypes.ATX_5 -> typography.h5
    MarkdownElementTypes.ATX_6 -> typography.h6
    else -> typography.paragraph
}
