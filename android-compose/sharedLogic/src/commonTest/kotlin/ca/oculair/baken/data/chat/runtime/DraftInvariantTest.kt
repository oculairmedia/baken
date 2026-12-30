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
        state.inFlight[state.draftKey]?.firstOrNull()?.let { expected.remove(it.text) }
        return ChatSessionReducer.sendSettled(state, failed = false)
    }

    private fun retry(): ChatSessionState {
        state.inFlight.values.flatten().forEach { expected.remove(it.text) }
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
        return ChatSessionReducer.beginSend(state, outgoing)
    }

    private fun succeed(): ChatSessionState {
        state.inFlight[state.draftKey]?.firstOrNull()?.let { expected.remove(it.text) }
        return ChatSessionReducer.sendSucceeded(state)
    }

    private fun fail(): ChatSessionState {
        val draft = state.inFlight[state.draftKey]?.firstOrNull() ?: return state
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
        listOf(state.parked, state.inFlight).forEach { drafts ->
            drafts.forEach { (key, queue) -> queue.forEach { record(key.conversation, it) } }
        }
        assertEquals(expected.toMap(), actual.toMap())
        assertEquals(state.draftKey in state.inFlight, state.isSending)
        assertEquals(!state.isSending, ChatSessionReducer.canSend(state.copy(connectionState = ChatConnectionState.Live)))
    }
}
