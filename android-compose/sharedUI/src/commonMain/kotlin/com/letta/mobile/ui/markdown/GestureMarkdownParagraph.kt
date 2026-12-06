package com.letta.mobile.ui.markdown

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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import com.mikepenz.markdown.annotator.annotatorSettings
import com.mikepenz.markdown.annotator.buildMarkdownAnnotatedString
import com.mikepenz.markdown.compose.elements.MarkdownParagraph
import com.mikepenz.markdown.compose.elements.MarkdownText
import com.mikepenz.markdown.compose.components.MarkdownComponentModel

@Composable
internal fun GestureMarkdownParagraph(model: MarkdownComponentModel, background: ((String) -> Unit)?) {
    val style = model.typography.paragraph
    if (background == null) {
        MarkdownParagraph(model.content, model.node, style = style)
        return
    }
    val settings = annotatorSettings()
    val text = buildAnnotatedString {
        pushStyle(style.toSpanStyle())
        buildMarkdownAnnotatedString(content = model.content, node = model.node, annotatorSettings = settings)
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
            modifier = Modifier.pointerInput(background) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.type != PointerEventType.Press) continue
                        val secondary = event.buttons.isSecondaryPressed
                        val modified = event.buttons.isPrimaryPressed &&
                            (event.keyboardModifiers.isCtrlPressed || event.keyboardModifiers.isMetaPressed)
                        if (!secondary && !modified) continue
                        val change = event.changes.firstOrNull() ?: continue
                        val url = layout?.httpLinkAt(change.position) ?: continue
                        change.consume()
                        if (secondary) menuUrl = url else background(url)
                    }
                }
            },
        )
        val url = menuUrl
        DropdownMenu(expanded = url != null, onDismissRequest = { menuUrl = null }) {
            DropdownMenuItem(text = { Text("Open in new tab") }, onClick = {
                menuUrl = null
                if (url != null) background(url)
            })
        }
    }
}

private fun TextLayoutResult.httpLinkAt(point: Offset): String? {
    val text = layoutInput.text
    val offset = getOffsetForPosition(point)
    if (offset !in text.indices || !getBoundingBox(offset).contains(point)) return null
    val link = text.getLinkAnnotations(offset, offset + 1).firstOrNull()?.item as? LinkAnnotation.Url
    return link?.url?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
}
