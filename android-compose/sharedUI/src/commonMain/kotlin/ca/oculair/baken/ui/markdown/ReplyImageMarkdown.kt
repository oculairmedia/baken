package ca.oculair.baken.ui.markdown

import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.findChildOfType

/** A reference without a matching definition stays in the original text. */
internal fun ASTNode.picture(text: String, definitions: Map<String, String>): ReplyPart.Picture? {
    val link = children.lastOrNull() ?: return null
    val label = link.findChildOfType(MarkdownElementTypes.LINK_LABEL)?.unescapedText(text)
    val destination = link.findChildOfType(MarkdownElementTypes.LINK_DESTINATION)?.unescapedText(text)
        ?: label?.let(definitions::get) ?: return null
    val span = link.findChildOfType(MarkdownElementTypes.LINK_TEXT)?.unescapedText(text) ?: label.orEmpty()
    return ReplyPart.Picture(span.removeSurrounding("[", "]"), destination.removeSurrounding("<", ">"))
}

internal fun ReplyPart.Picture.inlineText(text: String, node: ASTNode, block: ASTNode, imageLabel: String): String {
    if (text.substring(block.startOffset, block.endOffset).trim() == text.substring(node.startOffset, node.endOffset)) return ""
    val label = alt.ifBlank { imageLabel }.escapedForMarkdown("\\[]*_`<>!&")
    if (generateSequence(node.parent) { it.parent }.any { it.type == MarkdownElementTypes.LINK_TEXT }) return label
    return link?.let { "[$label](${it.escapedForMarkdown("\\()")})" } ?: label
}

private fun String.escapedForMarkdown(special: String): String = buildString {
    for (char in this@escapedForMarkdown) {
        if (char in special) append('\\')
        append(char)
    }
}
