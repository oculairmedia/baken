package com.letta.mobile.ui.perf

import com.letta.mobile.data.chat.runtime.ChatConversationSummary
import com.letta.mobile.data.model.UiMessage
import com.letta.mobile.data.model.UiToolCall

/**
 * The long conversation the perf harness scrolls: turns of a prompt, reasoning, a tool call and a
 * markdown answer (headings, lists, a code block, a table), so every common row kind and the
 * markdown renderer are on screen. Synthetic and deterministic, so runs compare.
 */
internal object PerfTranscript {
    const val CONVERSATION_ID: String = "perf-transcript"
    const val AGENT_ID: String = "perf-agent"

    fun messages(turns: Int): List<UiMessage> = (0 until turns).flatMap(::turn)

    /** The conversation's list row. */
    fun summary(messages: List<UiMessage>): ChatConversationSummary = ChatConversationSummary(
        id = CONVERSATION_ID,
        title = "Perf transcript",
        agentName = "Perf agent",
        updatedAtLabel = "Now",
        lastMessagePreview = messages.lastOrNull()?.content.orEmpty().take(PREVIEW_CHARS),
        agentId = AGENT_ID,
    )

    private fun turn(index: Int): List<UiMessage> {
        val run = "perf-run-$index"
        val minute = index % MINUTES
        val hour = START_HOUR + index / MINUTES % HOURS
        fun at(second: Int) = "2026-12-01T${hour.pad()}:${minute.pad()}:${second.pad()}Z"
        return listOf(
            UiMessage(
                id = "perf-$index-user",
                role = "user",
                content = PROMPTS[index % PROMPTS.size] + " (turn ${index + 1})",
                timestamp = at(0),
            ),
            UiMessage(
                id = "perf-$index-reasoning",
                role = "assistant",
                content = "Reading the request, then checking the module graph before answering.",
                timestamp = at(SECOND_REASONING),
                runId = run,
                agentId = AGENT_ID,
                stepId = "$run-reasoning",
                isReasoning = true,
            ),
            UiMessage(
                id = "perf-$index-tool",
                role = "assistant",
                content = "",
                timestamp = at(SECOND_TOOL),
                runId = run,
                agentId = AGENT_ID,
                stepId = "$run-tool",
                toolCalls = listOf(
                    UiToolCall(
                        name = "search_files",
                        arguments = """{"query":"FrameClock","path":"sharedUI/src"}""",
                        result = "12 matches in 4 files",
                        status = "completed",
                        executionTimeMs = TOOL_MS + index % TOOL_MS,
                    ),
                ),
            ),
            UiMessage(
                id = "perf-$index-answer",
                role = "assistant",
                content = ANSWERS[index % ANSWERS.size],
                timestamp = at(SECOND_ANSWER),
                runId = run,
                agentId = AGENT_ID,
                stepId = "$run-answer",
            ),
        )
    }

    private fun Int.pad() = toString().padStart(2, '0')

    private val PROMPTS = listOf(
        "Why does the timeline stutter when a long code block scrolls into view?",
        "Summarise what changed in the canvas module this week.",
        "Can you compare the two caching strategies and recommend one?",
        "Draft the release notes for the desktop build.",
    )

    private val ANSWERS = listOf(
        """
        ## Where the time goes

        The stutter comes from three places, in order of cost:

        1. **Markdown parsing** on first composition of each row.
        2. Syntax highlighting of fenced code, which runs per line.
        3. Measuring wrapped text twice when the row width changes.

        ```kotlin
        val parsed = remember(source) { parser.parse(source) }
        LazyColumn(state = listState) {
            items(rows, key = { it.id }) { row -> MessageRow(row, parsed) }
        }
        ```

        Caching the parse per message id removes most of the first item.
        """.trimIndent(),
        """
        This week the canvas module gained **board snapshots**, a faster hit test and a fix for
        stale selection outlines. The hit test now walks a spatial index instead of every shape,
        which matters on boards with a few hundred items. Selection outlines were drawn from the
        previous frame's bounds; they now read the live layout.

        - Snapshots: `BoardSnapshot.capture()` and `restore()`
        - Hit testing: `SpatialIndex` over shape bounds
        - Outline fix: bounds read during draw, not composition
        """.trimIndent(),
        """
        | Strategy | Hit rate | Memory | Notes |
        |---|---|---|---|
        | LRU by count | 82% | bounded | simple, predictable |
        | LRU by bytes | 88% | bounded | needs a size estimate |
        | Soft references | 91% | unbounded | GC decides, jittery |

        I'd take **LRU by bytes**: it keeps the hit rate close to soft references without
        handing the collector the decision of when to drop everything at once.
        """.trimIndent(),
        """
        ### Desktop release notes

        > Faster startup, smoother scrolling, and a smaller memory footprint.

        * The app now starts as a native executable.
        * Long conversations scroll without hitches.
        * Images in old messages are released when you scroll away.

        Thanks to everyone who filed reports with traces attached.
        """.trimIndent(),
    )

    private const val PREVIEW_CHARS = 80
    private const val MINUTES = 60
    private const val HOURS = 10
    private const val START_HOUR = 8
    private const val SECOND_REASONING = 5
    private const val SECOND_TOOL = 9
    private const val SECOND_ANSWER = 21
    private const val TOOL_MS = 40L
}
