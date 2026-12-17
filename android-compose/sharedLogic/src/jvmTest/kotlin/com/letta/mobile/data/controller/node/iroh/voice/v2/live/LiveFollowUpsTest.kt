package com.letta.mobile.data.controller.node.iroh.voice.v2.live

import com.letta.mobile.data.controller.node.iroh.voice.v2.routes.BackendCallRelay
import com.letta.mobile.data.controller.node.iroh.voice.v2.routes.RelayedCallTarget
import com.letta.mobile.data.messaging.AgentMessageClientId
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.transport.appserver.AppServerChannel
import com.letta.mobile.data.transport.appserver.AppServerInboundFrame
import com.letta.mobile.data.transport.appserver.AppServerLoopStatus
import com.letta.mobile.data.transport.appserver.AppServerReceivedFrame
import com.letta.mobile.data.transport.appserver.AppServerRuntimeScope
import com.letta.mobile.data.voice.backend.legacy.FakeBackendCall
import com.letta.mobile.data.voice.backend.wire.BackendEvent
import com.letta.mobile.data.voice.backend.wire.BackendEventType
import com.letta.mobile.data.voice.host.v2.base.VoiceCallId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A duplex call speaks the agent's unprompted follow-ups too: a reply in the call's own conversation that no line of the call
 * asked for (the answer to a mailbox request landing later) reaches a plugin that offered `host_followup` as one `followup.say`,
 * chosen by the same [com.letta.mobile.data.voice.responder.FollowUpAdmission] the cascade uses, read from the App Server feed
 * the call already has. Nothing is sent for a reply the call asked for, for tool, reasoning, user or reminder rows, twice for
 * the same words, to a plugin without `host_followup`, to a peer that may not read the chat, or after the call ended.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LiveFollowUpsTest {
    private val frames = MutableSharedFlow<AppServerReceivedFrame>(extraBufferCapacity = 64)
    private val runtime = AppServerRuntimeScope(agentId = AGENT, conversationId = CHAT)
    private var seq = 0L

    private fun TestScope.followUps(
        extensions: Set<String> = setOf("host_followup"),
        mayRead: () -> Boolean = { true },
    ): Pair<FakeBackendCall, LiveFollowUps> {
        val backend = FakeBackendCall(extensions)
        val followUps = LiveFollowUps(backend, AgentId(AGENT), ConversationId(CHAT), frames, mayRead, SETTLE)
        followUps.start(backgroundScope)
        runCurrent()
        return backend to followUps
    }

    private suspend fun emit(frame: AppServerInboundFrame) =
        frames.emit(AppServerReceivedFrame(AppServerChannel.Stream, frame, JsonObject(emptyMap())))

    /** The server says which inputs [run] consumed. */
    private suspend fun runs(run: String, vararg ids: String, scope: AppServerRuntimeScope = runtime) = emit(
        AppServerInboundFrame.UpdateLoopStatus(
            scope, ++seq, NOW, "k$seq", AppServerLoopStatus("PROCESSING_API_RESPONSE", listOf(run), mapOf(run to ids.toList())),
        ),
    )

    private suspend fun delta(type: String, otid: String, run: String, text: String, scope: AppServerRuntimeScope = runtime) = emit(
        AppServerInboundFrame.StreamDelta(
            scope, ++seq, NOW, "k$seq",
            buildJsonObject {
                put("message_type", type)
                put("otid", otid)
                put("id", "msg-$seq")
                put("run_id", run)
                put("content", text)
            },
        ),
    )

    private suspend fun said(otid: String, run: String, text: String) = delta(ASSISTANT, otid, run, text)

    private fun TestScope.settle() {
        runCurrent()
        advanceTimeBy(SETTLE + 1.seconds)
        runCurrent()
    }

    private fun FakeBackendCall.followUps(): List<BackendEvent> = sent.filter { it.type == BackendEventType.FOLLOWUP_SAY }

    @Test
    fun anUnpromptedReplyOfTheCallsAgentIsHandedToThePluginOnceAsAFollowUp() = runTest {
        val (backend, _) = followUps()
        runs(MAIL_RUN, MAILBOX_NOTICE)
        delta("user_message", "notice", MAIL_RUN, "You have unread mailbox messages.")
        delta("tool_call_message", "tool-1", MAIL_RUN, "agent_mailbox")
        said("answer", MAIL_RUN, "The venue replied: Friday's booking is confirmed. ")
        said("answer", MAIL_RUN, "They also sent the invoice. I filed it with the others.")
        settle()
        val say = backend.followUps().single()
        assertEquals("The venue replied: Friday's booking is confirmed. They also sent the invoice.", say.text)
        assertTrue(Regex("[A-Za-z0-9_-]{1,128}").matches(say.followupId!!), "a contract followup_id")
        assertEquals(null, say.inReplyTo, "a follow-up answers no user item")
        // The same row growing, settling again, or a later frame of the run: never a second follow-up for it.
        said("answer", MAIL_RUN, " Anything else?")
        settle()
        assertEquals(1, backend.followUps().size)
    }

    @Test
    fun aFollowUpIsCappedAtTheContractsLength() = runTest {
        val (backend, _) = followUps()
        runs(MAIL_RUN, MAILBOX_NOTICE)
        said("long", MAIL_RUN, "word ".repeat(120).trim() + ".")
        settle()
        val text = backend.followUps().single().text!!
        assertTrue(text.isNotBlank() && text.length <= MAX_CHARS, "at most $MAX_CHARS characters, got ${text.length}")
    }

    @Test
    fun aReplyTheCallAskedForAndToolReasoningUserAndReminderRowsAreNeverFollowUps() = runTest {
        val (backend, _) = followUps()
        // The voice's own delegation and the call's journal entry: replies the call asked for (spoken as the tool result).
        runs(DELEGATION_RUN, "voice-delegation-1")
        said("delegated", DELEGATION_RUN, "It is sunny in Lisbon.")
        runs(JOURNAL_RUN, "voice-call-call-1")
        said("noted", JOURNAL_RUN, "Noted.")
        // A run the server never attributed: not known to be unprompted, so not spoken.
        said("unknown", "run-unmapped", "Something nobody asked for.")
        // The mailbox run's own non-text rows and a reminder-only assistant row.
        runs(MAIL_RUN, MAILBOX_NOTICE)
        delta("reasoning_message", "think", MAIL_RUN, "I should check the mailbox.")
        delta("tool_return_message", "ret", MAIL_RUN, "{\"messages\":[]}")
        delta("user_message", "user", MAIL_RUN, "<system-reminder>You have mail.</system-reminder>")
        said("reminder", MAIL_RUN, "<system-reminder>Internal note.</system-reminder>")
        settle()
        assertEquals(emptyList(), backend.followUps())
    }

    @Test
    fun aReplyAlreadySpokenUnderAnotherKeyIsNotSaidAgain() = runTest {
        val (backend, _) = followUps()
        runs(MAIL_RUN, MAILBOX_NOTICE)
        said("streaming", MAIL_RUN, "The parcel arrived this morning.")
        settle()
        // The same message confirmed under its own id.
        said("confirmed", MAIL_RUN, "The parcel arrived this morning.")
        settle()
        assertEquals(1, backend.followUps().size)
    }

    @Test
    fun anotherConversationsRepliesAreNotThisCalls() = runTest {
        val (backend, _) = followUps()
        val other = AppServerRuntimeScope(agentId = AGENT, conversationId = "other-chat")
        runs(MAIL_RUN, MAILBOX_NOTICE, scope = other)
        delta(ASSISTANT, "elsewhere", MAIL_RUN, "Not for this call.", scope = other)
        settle()
        assertEquals(emptyList(), backend.followUps())
    }

    @Test
    fun aPluginWithoutHostFollowupIsNeverSentOne() = runTest {
        val (backend, _) = followUps(extensions = setOf("tools", "input_control"))
        runs(MAIL_RUN, MAILBOX_NOTICE)
        said("answer", MAIL_RUN, "The venue replied.")
        settle()
        assertEquals(emptyList(), backend.sent)
    }

    @Test
    fun aPeerThatMayNotReadTheChatIsNotToldItsReplies() = runTest {
        val (backend, _) = followUps(mayRead = { false })
        runs(MAIL_RUN, MAILBOX_NOTICE)
        said("answer", MAIL_RUN, "The venue replied.")
        settle()
        assertEquals(emptyList(), backend.sent)
    }

    @Test
    fun nothingIsSentAfterTheCallEnded() = runTest {
        val (backend, followUps) = followUps()
        runs(MAIL_RUN, MAILBOX_NOTICE)
        said("answer", MAIL_RUN, "The venue replied.")
        runCurrent()
        followUps.stop()
        settle()
        said("later", MAIL_RUN, "And one more thing.")
        settle()
        assertEquals(emptyList(), backend.sent)
    }

    @Test
    fun theRelayStartsFollowUpsWithTheCallAndStopsThemWhenItEnds() = runTest {
        val backend = FakeBackendCall(setOf("host_followup"))
        val target = RelayedCallTarget(VoiceCallId("call-1"), AgentId(AGENT), ConversationId(CHAT), "amphionlive")
        val followUps = LiveFollowUps(backend, AgentId(AGENT), ConversationId(CHAT), frames, { true }, SETTLE)
        val relay = BackendCallRelay(backend, target, backgroundScope, null, {}, { true }, followUps = followUps)
        runCurrent()
        runs(MAIL_RUN, MAILBOX_NOTICE)
        said("answer", MAIL_RUN, "The venue replied.")
        settle()
        assertEquals(listOf("The venue replied."), backend.followUps().map { it.text })
        relay.cancel()
        said("later", MAIL_RUN, "One more thing.")
        settle()
        assertEquals(1, backend.followUps().size, "nothing after the call ended")
    }

    private companion object {
        const val AGENT = "agent-1"
        const val CHAT = "chat-1"
        const val NOW = "2026-12-17T00:00:00Z"
        const val ASSISTANT = "assistant_message"
        const val MAIL_RUN = "run-mail"
        const val DELEGATION_RUN = "run-delegation"
        const val JOURNAL_RUN = "run-journal"
        const val MAX_CHARS = 280
        val SETTLE = 3.seconds
        val MAILBOX_NOTICE = AgentMessageClientId.encode("m1", "agent-sender", AGENT)
    }
}
