package com.letta.mobile.data.feed.client

import com.letta.mobile.data.feed.wire.ConversationFeedWire
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.transport.api.HostTurnRecord
import com.letta.mobile.data.transport.api.RuntimeTurnEventSource
import com.letta.mobile.runtime.RunId
import com.letta.mobile.runtime.RuntimeEventDraft
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Every `feed-open-turns` case through the real [FeedTimelineSource]: the pages a (re)connect reads and the frames the host
 * pushes, and exactly the host turn records the source hands the session after each of them.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FeedOpenTurnsFixtureTest {
    @Test
    fun everyCaseReportsTheTurnsTheJournalShowsTheHostRunning() = runTest {
        val fixture = LettaJson.wire.decodeFromString(Fixture.serializer(), feedOpenTurnsContractText)
        assertEquals(12, fixture.cases.size)
        fixture.cases.forEach { case -> run(fixture, case) }
    }

    private fun TestScope.run(fixture: Fixture, case: Case) {
        val host = ScriptedHost()
        val turns = RecordingTurns()
        val agent = AgentId(fixture.agentId)
        val conversation = ConversationId(fixture.conversationId)
        val source = FeedTimelineSource(host, agent, conversation, backgroundScope, turns = turns)
        source.start()
        runCurrent()
        case.steps.forEachIndexed { index, step ->
            step.read?.let(host::connect)
            step.push?.let(host.frames::tryEmit)
            runCurrent()
            val reported = turns.drain()
            reported.forEach { record ->
                assertEquals(agent, record.agentId, "${case.name} step $index agent")
                assertEquals(conversation, record.conversationId, "${case.name} step $index conversation")
            }
            assertEquals(
                step.reports.map { Triple(it.turn, it.runId, it.state) },
                reported.map { Triple(it.logicalRunId.value, it.serverRunId.value, it.state.name.lowercase()) },
                "${case.name} step $index",
            )
        }
        source.stop()
    }

    /** A host that answers each (re)connect's reads with the pages a step names, and pushes the frames it names. */
    private class ScriptedHost : FeedLink {
        private val session = MutableStateFlow<String?>(null)
        private val pages = ArrayDeque<JsonObject>()
        private var sessions = 0
        val frames = MutableSharedFlow<JsonObject>(extraBufferCapacity = FRAME_BUFFER)

        override val hostCapabilities: Set<String> =
            setOf(ConversationFeedWire.CAPABILITY, ConversationFeedWire.PUSH_CAPABILITY)
        override val connection: Flow<String?> = session
        override val pushes: Flow<JsonObject> = frames

        override suspend fun call(method: String, params: JsonObject): FeedReply =
            pages.removeFirstOrNull()?.let { FeedReply(success = true, result = it) }
                ?: FeedReply(success = false, error = "no_page")

        fun connect(answers: List<JsonObject>) {
            pages += answers
            sessions += 1
            session.value = "session#$sessions"
        }
    }

    /** The session side of the channel: what the feed reported, in order. */
    private class RecordingTurns : RuntimeTurnEventSource {
        private val records = mutableListOf<HostTurnRecord>()

        fun drain(): List<HostTurnRecord> = records.toList().also { records.clear() }

        override fun observeTurns(observer: (RuntimeEventDraft, RunId, RunId?) -> Unit): () -> Unit = {}

        override fun observeHostTurns(observer: (HostTurnRecord) -> Unit): () -> Unit = {}

        override fun reportHostTurns(records: List<HostTurnRecord>) {
            this.records += records
        }

        override suspend fun abortExact(agent: AgentId, conversation: com.letta.mobile.runtime.ConversationId, run: RunId) = false
    }

    @Serializable
    private data class Fixture(
        @SerialName("agent_id") val agentId: String,
        @SerialName("conversation_id") val conversationId: String,
        val cases: List<Case>,
    )

    @Serializable
    private data class Case(val name: String, val steps: List<Step>)

    @Serializable
    private data class Step(val read: List<JsonObject>? = null, val push: JsonObject? = null, val reports: List<Report>)

    @Serializable
    private data class Report(val turn: String, @SerialName("run_id") val runId: String, val state: String)

    private companion object {
        const val FRAME_BUFFER = 16
    }
}
