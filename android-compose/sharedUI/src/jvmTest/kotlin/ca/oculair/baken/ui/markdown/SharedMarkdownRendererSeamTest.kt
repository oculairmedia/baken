@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.markdown

import ca.oculair.baken.ui.markdown.speech.SpeechIndex
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.dp
import kotlin.test.assertTrue
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import kotlin.test.assertSame
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * letta-mobile-bglj6.1.16: a provided [SharedRichMarkdownRenderer] takes over the paint — the
 * host's rich renderer draws every non-blank body, with the streaming flag it needs to own the
 * reveal — while a missing provider keeps the shared default (covered by
 * [SharedMarkdownRecompositionTest]).
 */
class SharedMarkdownRendererSeamTest {
    @Test
    fun threeParagraphsHandOffWithoutRepeatingRequestsBetweenPieces() = runComposeUiTest {
        val source = "abc\n\ndef\n\nghi"
        val index = SpeechIndex(source) { it }
        val edge = mutableStateOf(0)
        val piece = mutableStateOf("abc d")
        val lines = mutableListOf<Rect>()
        val driver = SpeechFollow { rect, _ -> lines.add(rect) }
        setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalSpeechInk provides SpeechInk(index, piece.value, edge),
                    LocalSpeechFollow provides driver,
                ) { SharedMarkdownText(text = source) }
            }
        }
        onNodeWithText("ghi").assertExists()
        waitForIdle()
        assertEquals(1, lines.size)
        edge.value = 3
        waitForIdle()
        assertEquals(2, lines.size)
        piece.value = "abc def ghi"
        waitForIdle()
        assertEquals(2, lines.size)
        edge.value = 7
        waitForIdle()
        assertEquals(3, lines.size)
    }

    @Test
    fun tallReplyFollowsUntilTheReaderLeaves() = runComposeUiTest {
        val source = "hello world ".repeat(60).trim()
        val edge = mutableStateOf(0)
        val ink = SpeechInk(SpeechIndex(source) { it }, source, edge)
        val viewport = ScrollState(0)
        val lines = mutableListOf<Rect>()
        var following = true
        val driver = SpeechFollow { rect, scroll ->
            if (following) {
                lines.add(rect)
                scroll()
            }
        }
        setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalSpeechInk provides ink, LocalSpeechFollow provides driver) {
                    Box(Modifier.size(160.dp, 90.dp).verticalScroll(viewport)) {
                        SharedMarkdownText(text = source)
                    }
                }
            }
        }
        onNodeWithText(source).assertExists()
        waitForIdle()
        val start = viewport.value
        edge.value = source.length / 2
        waitForIdle()
        assertTrue(lines.last().top > lines.first().bottom)
        val position = viewport.value
        assertTrue(position > start, "The scroll container must move to follow the spoken line")
        following = false
        val previous = lines.toList()
        edge.value = source.length - 1
        waitForIdle()
        assertEquals(previous, lines)
        assertEquals(position, viewport.value)
    }

    @Test
    fun speechPreservesLayoutAndSemantics() = runComposeUiTest {
        val ink = mutableStateOf<SpeechInk?>(null)
        val body = "Hello world"
        setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalSpeechInk provides ink.value) { SharedMarkdownText(text = body) }
            }
        }
        fun layout(): TextLayoutResult {
            val layouts = mutableListOf<TextLayoutResult>()
            onNodeWithText(body).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
            return layouts.single()
        }
        val nodeId = onNodeWithText(body).fetchSemanticsNode().id
        val before = layout()
        fun assertUnchanged() {
            val current = layout()
            // Semantics can return a fresh result wrapper around the same measured paragraph.
            assertSame(before.multiParagraph, current.multiParagraph)
            assertEquals(before.size, current.size)
            assertEquals(before.layoutInput.text, current.layoutInput.text)
            assertEquals(nodeId, onNodeWithText(body).fetchSemanticsNode().id)
        }
        val edge = mutableStateOf(5)
        ink.value = SpeechInk(SpeechIndex(body) { it }, body, edge)
        assertUnchanged()
        edge.value = body.length
        assertUnchanged()
        ink.value = null
        assertUnchanged()
    }

    @Test
    fun aProvidedRendererPaintsEveryBodyWithItsStreamingFlag() = runComposeUiTest {
        val painted = mutableListOf<Pair<String, Boolean>>()
        val rich = SharedRichMarkdownRenderer { text, _, isStreaming, _ ->
            painted += text to isStreaming
        }
        setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalSharedRichMarkdownRenderer provides rich) {
                    SharedMarkdownText(text = SETTLED)
                    SharedMarkdownText(text = STREAMING, isStreaming = true)
                }
            }
        }
        waitForIdle()
        assertEquals(
            listOf(SETTLED to false, STREAMING to true),
            painted,
            "the rich renderer must receive both bodies with their streaming flags",
        )
    }

    @Test
    fun aProvidedRendererNeverSeesABlankBody() = runComposeUiTest {
        val painted = mutableListOf<String>()
        val rich = SharedRichMarkdownRenderer { text, _, _, _ -> painted += text }
        setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalSharedRichMarkdownRenderer provides rich) {
                    SharedMarkdownText(text = "")
                    SharedMarkdownText(text = BLANK)
                }
            }
        }
        waitForIdle()
        assertEquals(emptyList(), painted, "blank bodies stay with the default renderer's early return")
    }

    private companion object {
        const val SETTLED = "Settled prose."
        const val STREAMING = "Still landing"
        const val BLANK = "   "
    }
}
