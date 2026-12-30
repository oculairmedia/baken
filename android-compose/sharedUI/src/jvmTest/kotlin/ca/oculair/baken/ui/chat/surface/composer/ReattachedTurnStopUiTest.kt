@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.feed.client.FeedLink
import ca.oculair.baken.data.feed.client.FeedReply
import ca.oculair.baken.data.feed.client.FeedTimelineSource
import ca.oculair.baken.data.feed.wire.ConversationFeedWire
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.MessageContentPart
import ca.oculair.baken.data.presence.ActiveTurnSession
import ca.oculair.baken.data.presence.identity
import ca.oculair.baken.data.session.graph.bindSessionTurns
import ca.oculair.baken.data.timeline.Timeline
import ca.oculair.baken.data.timeline.TimelineSyncEvent
import ca.oculair.baken.data.transport.ServerFrame
import ca.oculair.baken.data.transport.api.ChannelTurnEventTap
import ca.oculair.baken.runtime.RunId
import ca.oculair.baken.ui.chat.session.ChatSurfaceMode
import ca.oculair.baken.ui.chat.session.TimelineChatRunControls
import ca.oculair.baken.ui.chat.session.TimelineChatSession
import ca.oculair.baken.ui.chat.session.TimelineChatSessionOptions
import ca.oculair.baken.ui.chat.session.TimelineChatSessionPort
import ca.oculair.baken.ui.chat.session.TimelineChatTarget
import ca.oculair.baken.ui.theme.TouchComposerDimens
import ca.oculair.baken.ui.theme.LocalReducedMotion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The chat path end to end at every width: a turn starts on this client's stream, the stream is severed, and the client
 * reconnects while the host still runs the turn. Stop shows again (inside the composer, at its control size), and pressing it
 * aborts exactly the run the host runs; the turn ends when the host's record closes it. Real channel tap, session owner, feed
 * source and shared port; only the host is scripted.
 */
class ReattachedTurnStopUiTest {
    @Test
    fun stopShowsAfterReattachingToARunningTurnAndAbortsThatRunAtEveryWidth() {
        for (width in WIDTHS) {
            runDesktopComposeUiTest(width = 1400, height = 900) { reattachAndStop(width) }
        }
    }

    private fun ComposeUiTest.reattachAndStop(width: Dp) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val host = ScriptedHost()
        val aborts = mutableListOf<RunId>()
        val tap = ChannelTurnEventTap(logicalRun = { RunId(LOCAL_MESSAGE) }, abort = { _, _, run ->
            aborts += run
            host.push(listOf(host.entry(STREAM_DELTA, stopReason(run.value, "cancelled")), host.entry(TURN_CLOSED, closed())))
            true
        })
        val session = ActiveTurnSession(scope)
        val detach = bindSessionTurns(session, tap)
        val port = port(session, tap, scope)
        FeedTimelineSource(host, AGENT, CONVERSATION, scope, turns = tap).start()
        host.connect(emptyList())
        show(width, port)

        // The send starts the turn on this client's stream; the host journals it, and the stream's first server frame
        // promotes the placeholder run to the one the host names.
        tap.publish(started("iroh-run-1"))
        host.push(listOf(host.entry(TURN_OPEN, JsonObject(emptyMap())), host.entry(STREAM_DELTA, text("Working"))))
        tap.publish(started(RUN))
        waitForIdle()
        assertStopInside(width)

        host.cut()
        tap.publish(ServerFrame.Error(id = "e", ts = "", code = CONNECTION_LOST, conversationId = CONVERSATION.value,
            turnId = TURN, runId = RUN))
        tap.publish(ServerFrame.TurnDone(id = "d", ts = "", turnId = TURN, runId = RUN, status = "failed"))
        waitForIdle()
        onAllNodesWithTag(ComposerTestTags.STOP).assertCountEquals(0)

        host.connect(listOf(host.entry(STREAM_DELTA, text("Working on it"))))
        waitForIdle()
        assertStopInside(width)

        onNodeWithTag(ComposerTestTags.STOP).performClick()
        waitForIdle()
        assertEquals(listOf(RunId(RUN)), aborts, "at $width")
        onAllNodesWithTag(ComposerTestTags.STOP).assertCountEquals(0)
        detach()
        session.close()
        scope.cancel()
    }

    private fun ComposeUiTest.show(width: Dp, port: TimelineChatSessionPort) {
        setContent {
            CompositionLocalProvider(LocalReducedMotion provides true) {
                MaterialTheme {
                    Box(Modifier.width(width).testTag(FRAME)) {
                        val ui by port.uiState.collectAsState()
                        val composer by port.composer.collectAsState()
                        ChatComposerPanel(ComposerInputs(composer = composer, actions = port.actions, uiState = ui,
                            mode = ChatSurfaceMode.FullScreen))
                    }
                }
            }
        }
        waitForIdle()
    }

    /** Stop is shown, whole inside the composer's frame, at the shared action-button size. */
    private fun ComposeUiTest.assertStopInside(width: Dp) {
        val frame = onNodeWithTag(FRAME).getUnclippedBoundsInRoot()
        val stop = onNodeWithTag(ComposerTestTags.STOP).getUnclippedBoundsInRoot()
        assertTrue(stop.left >= frame.left - TOLERANCE && stop.right <= frame.right + TOLERANCE, "stop $stop leaves $frame at $width")
        assertTrue(stop.top >= frame.top - TOLERANCE && stop.bottom <= frame.bottom + TOLERANCE, "stop $stop leaves $frame at $width")
        assertEquals(TouchComposerDimens.attachButton.value, (stop.right - stop.left).value, TOLERANCE.value, "stop width at $width")
        assertEquals(TouchComposerDimens.attachButton.value, (stop.bottom - stop.top).value, TOLERANCE.value, "stop height at $width")
    }

    /**
     * The shared port bound to the session's owner. Its stop names the exact server run the session bound to the turn it
     * captured, as the Android shell's abort hook does.
     */
    private fun port(session: ActiveTurnSession, tap: ChannelTurnEventTap, scope: CoroutineScope): TimelineChatSessionPort {
        val owner = session.owner(CONVERSATION, AGENT)
        val stop: suspend () -> Boolean = {
            owner.state.value.identity()?.let { captured ->
                session.serverRunId(CONVERSATION, captured)?.let { server ->
                    tap.abortExact(AGENT, ca.oculair.baken.runtime.ConversationId(CONVERSATION.value), RunId(server))
                }
            } ?: false
        }
        return TimelineChatSessionPort(
            QuietTimeline(),
            TimelineChatTarget(agentId = AGENT.value, agentName = "Nora", conversationId = CONVERSATION.value),
            scope,
            TimelineChatSessionOptions(controls = TimelineChatRunControls(stopRun = stop), activeTurnCoordinator = owner),
        )
    }

    /** The host's journal for the conversation, read on each (re)connect and pushed as it grows. */
    private class ScriptedHost : FeedLink {
        private val session = MutableStateFlow<String?>(null)
        private val frames = MutableSharedFlow<JsonObject>(extraBufferCapacity = FRAME_BUFFER)
        private val unread = mutableListOf<JsonObject>()
        private var sessions = 0
        private var seq = 0L

        override val hostCapabilities: Set<String> = setOf(ConversationFeedWire.CAPABILITY, ConversationFeedWire.PUSH_CAPABILITY)
        override val connection: Flow<String?> = session
        override val pushes: Flow<JsonObject> = frames

        fun entry(kind: String, payload: JsonObject): JsonObject = buildJsonObject {
            put("epoch", EPOCH)
            put("seq", ++seq)
            put("kind", kind)
            put("turn", JOURNAL_TURN)
            put("payload", payload)
        }

        /** A (re)connect: the next read answers the journal's entries since the client's cursor. */
        fun connect(entries: List<JsonObject>) {
            unread += entries
            sessions += 1
            session.value = "session#$sessions"
        }

        fun cut() {
            session.value = null
        }

        fun push(entries: List<JsonObject>) {
            frames.tryEmit(buildJsonObject {
                put("type", ConversationFeedWire.FRAME_TYPE)
                put("conversation", CONVERSATION.value)
                put("agent_id", AGENT.value)
                put("epoch", EPOCH)
                put("seq", seq)
                put("after_seq", seq - entries.size)
                put("entries", JsonArray(entries))
            })
        }

        override suspend fun call(method: String, params: JsonObject): FeedReply {
            val first = !params.containsKey(ConversationFeedWire.FROM)
            val page = buildJsonObject {
                put("mode", if (first) ConversationFeedWire.MODE_SNAPSHOT else ConversationFeedWire.MODE_REPLAY)
                if (first) put("resync_reason", ConversationFeedWire.RESYNC_NO_CURSOR)
                put("cursor", buildJsonObject {
                    put("epoch", EPOCH)
                    put("seq", seq)
                })
                put("base_seq", 0)
                put("head_seq", seq)
                put("has_more", false)
                put("entries", buildJsonArray { unread.forEach { add(it) } })
            }
            unread.clear()
            return FeedReply(success = true, result = page)
        }
    }

    private class QuietTimeline : TimelineChatSession {
        override val timeline = MutableStateFlow(Timeline(conversationId = CONVERSATION.value))
        override val events = MutableSharedFlow<TimelineSyncEvent>()

        override suspend fun hydrate() = Unit

        override suspend fun send(text: String, attachments: List<MessageContentPart.Image>) = Unit
    }

    private companion object {
        val WIDTHS = listOf(360.dp, 700.dp, 760.dp, 1200.dp)
        val TOLERANCE = 0.5.dp
        const val FRAME = "reattached-turn-frame"
        val AGENT = AgentId("agent-1")
        val CONVERSATION = ConversationId("conv-1")
        const val TURN = "turn-1"
        const val JOURNAL_TURN = "cm-1"
        const val LOCAL_MESSAGE = "cm-1"
        const val RUN = "local-run-7"
        const val EPOCH = 1L
        const val FRAME_BUFFER = 16
        const val CONNECTION_LOST = "connection_lost"
        const val STREAM_DELTA = ConversationFeedWire.KIND_STREAM_DELTA
        const val TURN_OPEN = ConversationFeedWire.KIND_TURN_OPEN
        const val TURN_CLOSED = ConversationFeedWire.KIND_TURN_CLOSED

        fun started(run: String) = ServerFrame.TurnStarted(id = "s-$run", ts = "", agentId = AGENT.value,
            conversationId = CONVERSATION.value, turnId = TURN, runId = run)

        fun text(content: String) = buildJsonObject {
            put("message_type", "assistant_message")
            put("id", "srv-lm-1")
            put("logical_message_id", "lm-1")
            put("turn_id", JOURNAL_TURN)
            put("run_id", RUN)
            put("content", content)
        }

        fun stopReason(run: String, reason: String) = buildJsonObject {
            put("message_type", "stop_reason")
            put("stop_reason", reason)
            put("run_id", run)
            put("turn_id", JOURNAL_TURN)
        }

        fun closed() = buildJsonObject { put("terminal_observed", true) }
    }
}
