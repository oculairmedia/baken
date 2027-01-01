package ca.oculair.baken.ui.components

import ca.oculair.baken.ui.markdown.SpeechAside
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.compose.elements.MarkdownTable
import com.mikepenz.markdown.compose.elements.MarkdownHighlightedCodeBlock
import dev.snipme.highlights.Highlights

/** Markdown components shared by settled and committed streaming blocks. */
internal fun richComponents(highlightsBuilder: Highlights.Builder) =
    markdownComponents(
        paragraph = { ca.oculair.baken.ui.markdown.SpeechParagraph(it) },
        heading1 = { ca.oculair.baken.ui.markdown.SpeechParagraph(it) },
        heading2 = { ca.oculair.baken.ui.markdown.SpeechParagraph(it) },
        heading3 = { ca.oculair.baken.ui.markdown.SpeechParagraph(it) },
        heading4 = { ca.oculair.baken.ui.markdown.SpeechParagraph(it) },
        heading5 = { ca.oculair.baken.ui.markdown.SpeechParagraph(it) },
        heading6 = { ca.oculair.baken.ui.markdown.SpeechParagraph(it) },
        setextHeading1 = { ca.oculair.baken.ui.markdown.SpeechParagraph(it) },
        setextHeading2 = { ca.oculair.baken.ui.markdown.SpeechParagraph(it) },
        table = { SpeechAside(it) { MarkdownTable(content = it.content, node = it.node, style = it.typography.table) } },
        codeBlock = { SpeechAside(it) {
            MarkdownHighlightedCodeBlock(
                content = it.content,
                node = it.node,
                highlightsBuilder = highlightsBuilder,
            )
        } },
        codeFence = { SpeechAside(it) {
            val (language, codeText) = extractCodeFenceInfo(it.content, it.node)
            when {
                language.equals("mermaid", ignoreCase = true) && codeText.isNotBlank() -> {
                    MermaidDiagram(source = codeText)
                }
                (language.equals("latex", ignoreCase = true) ||
                    language.equals("math", ignoreCase = true) ||
                    language.equals("tex", ignoreCase = true)) && codeText.isNotBlank() -> {
                    MathBlock(source = codeText, displayMode = true)
                }
                else -> {
                    CodeFenceWithHeader(
                        content = it.content,
                        node = it.node,
                        style = it.typography.code,
                    )
                }
            }
        } },
    )
