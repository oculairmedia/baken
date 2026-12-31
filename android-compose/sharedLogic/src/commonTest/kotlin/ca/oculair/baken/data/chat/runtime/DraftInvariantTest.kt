package ca.oculair.baken.data.chat.runtime

import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.MessageContentPart
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

class DraftInvariantTest {
    private val random = Random(3337)
    private val expected = mutableMapOf<String, String>()
    private var state = ChatSessionState()
    private val image = MessageContentPart.Image(base64 = "AAAA", mediaType = "image/png")

    @Test
    fun interleavedDraftsAlwaysStayWithTheirOwners() {
        repeat(2000) { step ->
            val id = state.selectedConversationId ?: "0"
            val other = random.nextInt(4).toString()
            state = when (random.nextInt(11)) {
                0 -> state.switchDraft(other, other)
                1 -> type(id, step)
                2 -> ChatSessionReducer.attachImage(state, image)
                3 -> send()
                4 -> fail()
                5 -> succeed()
                6 -> create(step.toString())
                7 -> state.withoutUnsentConversation(ConversationId(id))
                8 -> stop()
                9 -> retry()
                else -> state.forgetDrafts().also { expected.clear() }
            }
            verify()
        }
    }

    private fun stop(): ChatSessionState {
        val id = state.inFlight.keys.firstOrNull { it.origin == state.draftKey } ?: return state
        if (state.inFlight[id] == SendPhase.HandedOver) expected.remove(id.draft.text)
        val settled = id.settle(state)
        assertEquals(settled, id.settle(settled, "late"))
        return settled
    }

    @Test
    fun equalPayloadCannotSettleItsReplacement() {
        val draft = ChatComposerState(text = "same", pendingImageAttachments = listOf(image))
        val old = SendId(state.draftKey, draft)
        val next = SendId(state.draftKey, draft)
        val first = old.handOver(old.reserve(state))
        val replacement = next.reserve(old.settle(first))
        assertEquals(replacement, old.settle(replacement, "late refusal"))
        assertEquals(draft, next.settle(replacement).composer)
    }

    private fun retry(): ChatSessionState {
        state.inFlight.filterValues { it == SendPhase.HandedOver }.keys.forEach { expected.remove(it.draft.text) }
        return ChatSessionReducer.retryConnection(state, ChatSessionState())
    }

    private fun type(id: String, step: Int): ChatSessionState {
        if (state.selectedConversationId == null || state.composer.text.isNotEmpty()) return state
        expected[step.toString()] = id
        return ChatSessionReducer.updateComposerText(state, step.toString())
    }

    private fun send(): ChatSessionState {
        val outgoing = ChatComposerPolicy.beginSend(state.composer) ?: return state
        if (state.isSending) return state
        val id = SendId(state.draftKey, state.composer)
        val reserved = ChatSessionReducer.beginSend(state, outgoing, id = id)
        return if (random.nextBoolean()) id.handOver(reserved) else reserved
    }

    private fun succeed(): ChatSessionState {
        state.inFlight.keys.firstOrNull { it.origin == state.draftKey }?.draft?.let { expected.remove(it.text) }
        return ChatSessionReducer.sendSucceeded(state)
    }

    private fun fail(): ChatSessionState {
        val draft = state.inFlight.keys.firstOrNull { it.origin == state.draftKey }?.draft ?: return state
        return ChatSessionReducer.sendFailed(state, draft.text, draft.pendingImageAttachments, "failed")
    }

    private fun create(id: String): ChatSessionState {
        val row = ChatConversationSummary(id, id, id, "", "", agentId = id)
        val fresh = state.switchDraft(null, id).copy(conversations = state.conversations + row)
        expected["new$id"] = id
        val staged = ChatSessionReducer.updateComposerText(fresh, "new$id").handOverDraft(id)
        return ChatSessionReducer.selectConversation(staged, id)
    }

    private fun verify() {
        assertEquals(state.selectedConversationId, state.draftKey.conversation)
        val actual = mutableMapOf<String, String?>()
        fun record(chat: String?, draft: ChatComposerState) {
            if (draft.text.isNotEmpty()) assertEquals(null, actual.put(draft.text, chat))
        }
        record(state.selectedConversationId, state.composer)
        state.parked.forEach { (key, queue) -> queue.forEach { record(key.conversation, it) } }
        state.inFlight.keys.forEach { record(it.origin.conversation, it.draft) }
        assertEquals(expected.toMap(), actual.toMap())
        assertEquals(state.inFlight.keys.any { it.origin == state.draftKey }, state.isSending)
        assertEquals(!state.isSending, ChatSessionReducer.canSend(state.copy(connectionState = ChatConnectionState.Live)))
    }

    @Test
    fun canonicalRefusalKeepsReportedReason() {
        val id = SendId(state.draftKey, ChatComposerState("mine"))
        val failed = id.reserve(state).copy(connectionState = ChatConnectionState.Sending, errorMessage = "offline")
        val settled = id.settle(failed)
        assertEquals("offline", settled.errorMessage)
        assertEquals(id.draft, settled.composer)
    }

    @Test
    fun switchingAccountForgetsAllDraftsAndIgnoresOldCompletion() {
        val sameChat = state.draftKey
        val id = SendId(sameChat, ChatComposerState("old", listOf(image), appContext = "selected"))
        val old = id.reserve(state.copy(composer = id.draft, parked = mapOf(sameChat to listOf(id.draft))))
        val fresh = old.forgetDrafts()
        assertEquals(state, id.settle(fresh, "refused"))
    }

    private enum class Event {
        Append, Enqueue, Finish, Refuse, Cancel, Close, Retry, CancelAfterAppend, RetireCaptured, AcceptedAppendFailure,
    }

    private val historyId = SendId(state.draftKey, ChatComposerState("mine", listOf(image), appContext = "selected"))

    @Test
    fun allBoundedSendHistories() {
        val id = historyId
        for (route in listOf("timeline", "web", "canonical", "remote")) {
            visit(id.reserve(state), "reserved", 5, route)
        }
    }

    private fun visit(current: ChatSessionState, owner: String, depth: Int, route: String) {
        val id = historyId
        assertEquals(if (owner == "field") id.draft else ChatComposerState(), current.composer)
        assertEquals(owner == "reserved" || owner == "visible", id in current.inFlight)
        assertEquals(emptyMap(), current.parked)
        if (depth == 0) return
        for (event in Event.entries) {
            if (event in listOf(Event.Enqueue, Event.RetireCaptured, Event.AcceptedAppendFailure) && route != "canonical") continue
            visit(transition(current, event), expected(owner, event), depth - 1, route)
        }
    }

    private fun transition(current: ChatSessionState, event: Event) = when (event) {
        Event.Append, Event.Enqueue -> historyId.handOver(current)
        Event.Retry -> ChatSessionReducer.retryConnection(current, state)
        Event.RetireCaptured -> current
        Event.Refuse -> historyId.settle(current, "refused")
        Event.CancelAfterAppend, Event.AcceptedAppendFailure -> historyId.settle(historyId.handOver(current))
        Event.Close -> current.forgetDrafts()
        else -> historyId.settle(current)
    }

    private fun expected(owner: String, event: Event): String = when {
        event == Event.Close -> "closed"
        event == Event.RetireCaptured -> owner
        event == Event.Retry && owner == "reserved" -> owner
        owner == "reserved" && event in listOf(Event.CancelAfterAppend, Event.AcceptedAppendFailure) -> "row"
        owner == "reserved" -> if (event == Event.Append || event == Event.Enqueue) "visible" else "field"
        owner == "visible" && event == Event.Refuse -> "field"
        owner == "visible" && event !in listOf(Event.Append, Event.Enqueue) -> "row"
        else -> owner
    }
}
