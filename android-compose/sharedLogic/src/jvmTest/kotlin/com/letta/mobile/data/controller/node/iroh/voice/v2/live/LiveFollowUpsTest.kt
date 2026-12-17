package com.letta.mobile.data.controller.node.iroh.voice.v2.live

import com.letta.mobile.data.controller.node.iroh.voice.v2.routes.BackendCallRelay
import com.letta.mobile.data.controller.node.iroh.voice.v2.routes.LiveOpeningFilter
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
import com.letta.mobile.data.voice.backend.port.BackendCall
import com.letta.mobile.data.voice.backend.wire.BackendEndReason
import com.letta.mobile.data.voice.backend.wire.BackendEvent
import com.letta.mobile.data.voice.backend.wire.BackendEventType
import com.letta.mobile.data.voice.host.v2.base.VoiceCallId
import com.letta.mobile.data.voice.host.v2.live.LiveEventType
import java.nio.charset.MalformedInputException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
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

    /** The server says which inputs each of several runs consumed, in one status. */
    private suspend fun runsAll(inputs: Map<String, List<String>>) = emit(
        AppServerInboundFrame.UpdateLoopStatus(
            runtime, ++seq, NOW, "k$seq", AppServerLoopStatus("PROCESSING_API_RESPONSE", inputs.keys.toList(), inputs),
        ),
    )

    /** One message row of the call's conversation as the App Server streams it. */
    private data class Row(val type: String = ASSISTANT, val otid: String, val run: String, val text: String)

    private suspend fun delta(row: Row, scope: AppServerRuntimeScope = runtime) = emit(
        AppServerInboundFrame.StreamDelta(
            scope, ++seq, NOW, "k$seq",
            buildJsonObject {
                put("message_type", row.type)
                put("otid", row.otid)
                put("id", "msg-$seq")
                put("run_id", row.run)
                put("content", row.text)
            },
        ),
    )

    private suspend fun said(otid: String, run: String, text: String) = delta(Row(otid = otid, run = run, text = text))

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
        delta(Row(type = "user_message", otid = "notice", run = MAIL_RUN, text = "You have unread mailbox messages."))
        delta(Row(type = "tool_call_message", otid = "tool-1", run = MAIL_RUN, text = "agent_mailbox"))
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
        delta(Row(type = "reasoning_message", otid = "think", run = MAIL_RUN, text = "I should check the mailbox."))
        delta(Row(type = "tool_return_message", otid = "ret", run = MAIL_RUN, text = "{\"messages\":[]}"))
        delta(Row(type = "user_message", otid = "user", run = MAIL_RUN, text = "<system-reminder>You have mail.</system-reminder>"))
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
        delta(Row(otid = "elsewhere", run = MAIL_RUN, text = "Not for this call."), scope = other)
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

    @Test
    fun aCapNeverCutsInsideASurrogatePair() {
        // CJK has no space to cut at, so the cut falls at MAX_CHARS - 1: right between the emoji's two halves.
        val text = "漢".repeat(278) + "😀" + "漢".repeat(10)
        val capped = LiveFollowUps.capped(text)
        assertTrue(capped.length <= MAX_CHARS, "at most $MAX_CHARS characters, got ${capped.length}")
        capped.forEachIndexed { i, c ->
            if (c.isHighSurrogate()) assertTrue(i + 1 < capped.length && capped[i + 1].isLowSurrogate(), "a lone high surrogate at $i")
            if (c.isLowSurrogate()) assertTrue(i > 0 && capped[i - 1].isHighSurrogate(), "a lone low surrogate at $i")
        }
    }

    @Test
    fun aFollowUpTheTransportCannotEncodeIsDroppedAndTheCallGoesOn() = runTest {
        val backend = RefusingBackendCall()
        val call = Job()
        val callScope = CoroutineScope(coroutineContext.minusKey(Job) + call + CoroutineExceptionHandler { _, _ -> })
        LiveFollowUps(backend, AgentId(AGENT), ConversationId(CHAT), frames, { true }, SETTLE).start(callScope)
        runCurrent()
        runs(MAIL_RUN, MAILBOX_NOTICE)
        said("bad", MAIL_RUN, "This one is malformed.")
        settle()
        assertTrue(call.isActive, "a follow-up that cannot be sent never ends the call")
        said("good", MAIL_RUN, "This one is fine.")
        settle()
        assertEquals(listOf("This one is fine."), backend.sent.map { it.text })
        call.cancel()
    }

    @Test
    fun theHostSendsNoMoreThanTheContractsFollowUpsPerCall() = runTest {
        val (backend, _) = followUps()
        runs(MAIL_RUN, MAILBOX_NOTICE)
        repeat(MAX_PER_CALL + 6) { n -> said("row-$n", MAIL_RUN, "Update number $n arrived.") }
        settle()
        assertEquals(MAX_PER_CALL, backend.followUps().size, "the contract's per-call limit")
        assertEquals(MAX_PER_CALL, backend.followUps().mapNotNull { it.followupId }.toSet().size, "each id once")
    }

    @Test
    fun everyRunOfOneStatusIsAttributedNotOnlyTheFirstThatChangedTheState() = runTest {
        val (backend, _) = followUps()
        // One status names a run the call asked for first, then an unprompted one: both are read.
        runsAll(linkedMapOf(DELEGATION_RUN to listOf("voice-delegation-1"), MAIL_RUN to listOf(MAILBOX_NOTICE)))
        said("delegated", DELEGATION_RUN, "It is sunny in Lisbon.")
        said("answer", MAIL_RUN, "The venue replied.")
        settle()
        assertEquals(listOf("The venue replied."), backend.followUps().map { it.text })
    }

    @Test
    fun aFollowUpThatIsTheFirstReplyOfAnUnseededCallIsNotHiddenAsItsOpening() = runTest {
        val backend = FakeBackendCall(setOf("host_followup"))
        val target = RelayedCallTarget(VoiceCallId("call-1"), AgentId(AGENT), ConversationId(CHAT), "amphionlive")
        val opening = LiveOpeningFilter(seeded = false)
        val out = mutableListOf<String>()
        val relay = BackendCallRelay(backend, target, backgroundScope, null, { out += it }, { !opening.drops(it) })
        relay.fromBackend(
            BackendEvent(type = BackendEventType.REPLY_STARTED, tMs = 1, responseId = "resp-1", itemId = "item-a1", followupId = "followup_1"),
        )
        relay.fromBackend(BackendEvent(type = BackendEventType.REPLY_TEXT, tMs = 2, responseId = "resp-1", itemId = "item-a1", delta = "The venue replied."))
        val types = out.mapNotNull { LiveVoiceBridge.decode(it)?.type }
        assertEquals(
            listOf(LiveEventType.RESPONSE_CREATED, LiveEventType.ITEM_CREATED, LiveEventType.RESPONSE_TRANSCRIPT_DELTA),
            types,
            "the follow-up reaches the device",
        )
        // The model's own opening, after it, is still the opening and still hidden.
        relay.fromBackend(BackendEvent(type = BackendEventType.REPLY_STARTED, tMs = 3, responseId = "resp-2", itemId = "item-a2"))
        assertFalse(out.any { "resp-2" in it }, "the opening is still hidden")
    }

    /** A transport that cannot encode a follow-up whose text says "malformed" (a lone surrogate on a real socket). */
    private class RefusingBackendCall : BackendCall {
        override val extensions = setOf("host_followup")
        override val events: Flow<BackendEvent> = emptyFlow()
        val sent = mutableListOf<BackendEvent>()

        override suspend fun send(event: BackendEvent) {
            if (event.text?.contains("malformed") == true) throw MalformedInputException(1)
            sent += event
        }

        override suspend fun end(reason: BackendEndReason) = Unit

        override fun close() = Unit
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
        const val MAX_PER_CALL = 256
        val SETTLE = 3.seconds
        val MAILBOX_NOTICE = AgentMessageClientId.encode("m1", "agent-sender", AGENT)
    }
}
