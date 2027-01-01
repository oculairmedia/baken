package ca.oculair.baken.ui.markdown

import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.parser.MarkdownParser

private const val MAX_DATA_CHARS = 1_398_100
private val embedded = Regex("data:image/(png|jpeg|gif|webp);base64,", RegexOption.IGNORE_CASE)
private val network = Regex("""https?://[^/\s?#]+[^\s<>]*""", RegexOption.IGNORE_CASE)

/** Only network addresses can be offered to an external browser. */
internal enum class ReplyAddress { Network, Embedded, Unavailable, Incomplete }

/** Bound base64 input before handing it to Coil (at most one MiB decoded). */
internal fun replyAddress(address: String, complete: Boolean = true): ReplyAddress = when {
    !complete -> ReplyAddress.Incomplete
    network.matches(address) -> ReplyAddress.Network
    embedded.matchesAt(address, 0) && address.substringAfter(',').length in 1..MAX_DATA_CHARS -> ReplyAddress.Embedded
    else -> ReplyAddress.Unavailable
}

/** Text parts go back to the host renderer; image parts never enter its placeholder pipeline. */
internal sealed interface ReplyPart {
    data class Body(val text: String) : ReplyPart
    data class Picture(val alt: String, val address: String) : ReplyPart {
        val kind = replyAddress(address)
        val link = address.takeIf { kind == ReplyAddress.Network }
    }
}

/** Use the chat grammar so literal examples in fences and code spans stay intact. */
internal fun replyParts(
    source: String,
    streaming: Boolean,
    definitions: Map<String, String> = markdownReferenceDefinitions(source),
    imageLabel: String = "",
): List<ReplyPart> {
    val text = if (streaming) stablePrefix(source) else source
    if ("![" !in text) return plainReply(text)
    val root = MarkdownParser(ChatMarkdownFlavourDescriptor()).buildMarkdownTreeFromString(text)
    return buildList {
        var offset = 0
        for (block in root.children) {
            val images = block.images().mapNotNull { node -> node.picture(text, definitions)?.let { node to it } }.toList()
            if (images.isEmpty()) continue
            var body = text.substring(offset, block.endOffset)
            for ((node, picture) in images.asReversed()) {
                val replacement = picture.inlineText(text, node, block, imageLabel)
                body = body.replaceRange(node.startOffset - offset, node.endOffset - offset, replacement)
            }
            appendBody(body)
            images.forEach { add(it.second) }
            offset = block.endOffset
        }
        appendBody(text.substring(offset))
    }
}

private fun plainReply(text: String): List<ReplyPart> = if (text.isEmpty()) emptyList() else listOf(ReplyPart.Body(text))

private fun MutableList<ReplyPart>.appendBody(text: String) {
    if (text.isNotBlank()) add(ReplyPart.Body(text.trim('\n')))
}

private fun ASTNode.images(): Sequence<ASTNode> = when (type) {
    MarkdownElementTypes.IMAGE -> sequenceOf(this)
    else -> children.asSequence().flatMap { it.images() }
}

private const val MAX_ALT = 256
private const val MAX_ADDRESS = 2048

/** Only suspend a destination once the alt and opening parenthesis establish image intent. */
private fun stablePrefix(text: String): String {
    val start = text.lastIndexOf("![")
    if (start < 0 || start < text.lastIndexOf('\n')) return text
    val opener = text.indexOf("](", start)
    if (opener < 0 || opener - start > MAX_ALT + 2) return text
    val address = text.substring(opener + 2)
    if (!unfinishedDestination(address)) return text
    // Ask the same grammar whether completing the candidate would produce an image, not code.
    val probe = text.take(opener + 2) + "x)"
    val tree = MarkdownParser(ChatMarkdownFlavourDescriptor()).buildMarkdownTreeFromString(probe)
    return if (tree.images().any { it.startOffset == start }) text.take(start) else text
}

private fun unfinishedDestination(address: String): Boolean {
    if (address.length > MAX_ADDRESS && !address.startsWith("data:", ignoreCase = true)) return false
    return address.none { it.isWhitespace() || it == ')' || it == '`' }
}
