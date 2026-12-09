package com.letta.mobile.data.shellstate.drafts

import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.shellstate.ComposerDraftConversation
import com.letta.mobile.data.shellstate.ComposerDraftKeys
import com.letta.mobile.data.shellstate.ShellStateActor
import com.letta.mobile.data.shellstate.ShellStateEditOutcome
import com.letta.mobile.data.shellstate.ShellStateEntry
import com.letta.mobile.data.shellstate.ShellStateSnapshot
import com.letta.mobile.data.shellstate.shared.SharedShellState
import com.letta.mobile.data.shellstate.shared.ShellStateLink
import com.letta.mobile.data.shellstate.shared.ShellStateReply
import com.letta.mobile.data.shellstate.wire.ShellStateWire
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Drafts on the host's shell state document: saved, read back, removed, bounded, and never sent when unchanged. */
class SharedShellComposerDraftsTest {
    private val conversation = ComposerDraftConversation("conv-1")
    private val key = ComposerDraftKeys.NAMESPACE + conversation.value

    @Test
    fun aSavedDraftIsReadBack() = runTest {
        val host = FakeHost()
        val drafts = SharedShellComposerDrafts(SharedShellState(host).also { it.refresh() })
        assertEquals(ShellStateEditOutcome.APPLIED, drafts.save(conversation, "hello"))
        assertEquals(JsonPrimitive("hello"), host.entries.getValue(key).value)
        assertEquals("hello", drafts.saved(conversation).first())
    }

    @Test
    fun aBlankSaveRemovesTheDraft() = runTest {
        val host = FakeHost().apply { write(key, JsonPrimitive("hello")) }
        val drafts = SharedShellComposerDrafts(SharedShellState(host).also { it.refresh() })
        assertEquals(ShellStateEditOutcome.APPLIED, drafts.save(conversation, "   "))
        assertFalse(key in host.entries)
        assertNull(drafts.saved(conversation).first())
    }

    @Test
    fun anUnchangedSaveAndAClearOfNothingSendNothing() = runTest {
        val host = FakeHost().apply { write(key, JsonPrimitive("hello")) }
        val drafts = SharedShellComposerDrafts(SharedShellState(host).also { it.refresh() })
        drafts.save(conversation, "hello")
        drafts.clear(ComposerDraftConversation("conv-2"))
        assertEquals(0, host.proposals)
    }

    @Test
    fun aNewDraftPastTheCapRemovesTheOldestOthersInTheSameProposal() = runTest {
        val host = FakeHost()
        repeat(ComposerDraftKeys.MAX_SAVED_DRAFTS) { index ->
            host.write(ComposerDraftKeys.NAMESPACE + "old-$index", JsonPrimitive("draft $index"), updatedAtMs = index.toLong())
        }
        val drafts = SharedShellComposerDrafts(SharedShellState(host).also { it.refresh() })
        assertEquals(ShellStateEditOutcome.APPLIED, drafts.save(conversation, "fresh"))
        assertEquals(1, host.proposals, "the write and the eviction are one proposal")
        assertFalse(ComposerDraftKeys.NAMESPACE + "old-0" in host.entries, "the least recently written draft goes")
        assertTrue(ComposerDraftKeys.NAMESPACE + "old-1" in host.entries)
        assertEquals(ComposerDraftKeys.MAX_SAVED_DRAFTS, host.entries.keys.count(ComposerDraftKeys::isDraftKey))
    }

    @Test
    fun aConflictWithAnotherDeviceIsProposedOnceMoreOnTheRereadDocument() = runTest {
        val host = FakeHost().apply { write(key, JsonPrimitive("old")) }
        val shared = SharedShellState(host).also { it.refresh() }
        host.write(key, JsonPrimitive("from the other device"))
        assertEquals(ShellStateEditOutcome.APPLIED, SharedShellComposerDrafts(shared).save(conversation, "mine"))
        assertEquals(JsonPrimitive("mine"), host.entries.getValue(key).value)
    }

    @Test
    fun aConversationWhoseIdCannotBeAKeyIsRefusedWithoutAProposal() = runTest {
        val host = FakeHost()
        val drafts = SharedShellComposerDrafts(SharedShellState(host).also { it.refresh() })
        assertEquals(ShellStateEditOutcome.REFUSED, drafts.save(ComposerDraftConversation("Not A Key"), "hello"))
        assertEquals(0, host.proposals)
        assertNull(drafts.saved(ComposerDraftConversation("Not A Key")).first())
    }

    /** A host serving shell state v1 in memory, as the host's store does. */
    private class FakeHost : ShellStateLink {
        private var revision = 0L
        val entries = linkedMapOf<String, ShellStateEntry>()
        var proposals = 0

        override val hostCapabilities: Set<String> = setOf(ShellStateWire.CAPABILITY)
        override val currentConnection: String = "session"
        override val connection: Flow<String?> = flowOf("session")
        override val pushes: Flow<JsonObject> = emptyFlow()

        fun write(key: String, value: JsonElement, updatedAtMs: Long = 1L) {
            revision += 1
            entries[key] = ShellStateEntry(value, revision, ShellStateActor.User("other"), updatedAtMs)
        }

        override suspend fun call(method: String, params: JsonObject): ShellStateReply =
            if (method == ShellStateWire.GET) ShellStateReply(true, encode()) else propose(params)

        private fun propose(params: JsonObject): ShellStateReply {
            proposals += 1
            val changes = params.getValue(ShellStateWire.CHANGES).jsonArray.map { it.jsonObject }
            val stale = changes.any { change ->
                val changeKey = change.getValue(ShellStateWire.KEY).jsonPrimitive.content
                (entries[changeKey]?.revision ?: 0L) != change.getValue(ShellStateWire.EXPECTED_REVISION).jsonPrimitive.long
            }
            if (stale) return ShellStateReply(false, error = ShellStateWire.REVISION_CONFLICT)
            revision += 1
            changes.forEach(::applyChange)
            return ShellStateReply(true, encode())
        }

        private fun applyChange(change: JsonObject) {
            val changeKey = change.getValue(ShellStateWire.KEY).jsonPrimitive.content
            val value = change[ShellStateWire.VALUE]
            if (value == null) entries.remove(changeKey)
            else entries[changeKey] = ShellStateEntry(value, revision, ShellStateActor.User("this"), revision * TIME_STEP_MS)
        }

        private fun encode(): JsonObject {
            val snapshot = ShellStateSnapshot(1, revision, entries.toMap())
            return LettaJson.persisted.encodeToJsonElement(ShellStateSnapshot.serializer(), snapshot).jsonObject
        }

        private companion object {
            const val TIME_STEP_MS = 1_000L
        }
    }
}
