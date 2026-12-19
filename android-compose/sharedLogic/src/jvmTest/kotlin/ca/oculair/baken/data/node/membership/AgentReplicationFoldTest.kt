package ca.oculair.baken.data.node.membership

import ca.oculair.baken.core.ffi.CatalogHolding
import ca.oculair.baken.core.ffi.Member
import ca.oculair.baken.core.ffi.MemberStatus
import ca.oculair.baken.core.ffi.MembershipView
import ca.oculair.baken.core.ffi.PeerAddress
import ca.oculair.baken.core.ffi.PeerPresence
import ca.oculair.baken.core.ffi.ReplicationStatus
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.CoreNodeHandle
import ca.oculair.baken.data.node.placement.AgentReplication
import ca.oculair.baken.data.node.placement.ReplicationIndicator
import java.io.File
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/**
 * replication-v1 R-9 against the shared fixture `replication/replication-v1.json`: a core status and the holder's
 * presence (through the real roster mapping) fold into the indicator the shell shows, and the fold over a core node's
 * streams follows the status as it changes.
 */
class AgentReplicationFoldTest {
    private val fixture: JsonObject = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
        .map { File(it, "docs/reference/contracts/replication/replication-v1.json") }
        .first { it.isFile }
        .readText()
        .let { Json.parseToJsonElement(it).jsonObject }
    private val ids = fixture.getValue("ids").jsonObject.mapValues { it.value.jsonPrimitive.content }

    @Test
    fun theFoldFollowsTheSharedFixture() {
        val cases = fixture.getValue("fold").jsonArray.map { it.jsonObject }
        assertTrue(cases.size >= 5)
        for (case in cases) {
            val name = case.getValue("name").jsonPrimitive.content
            val self = ids.getValue(case.getValue("self").jsonPrimitive.content)
            val status = (case.getValue("status") as? JsonObject)?.let(::status)
            val roster = roster(self, status?.holder, case.getValue("holder_presence") as? JsonObject)
            val folded = status?.let { indicatorOf(it, roster) }?.indicator
            assertEquals(expected(case.getValue("expect")), folded, name)
        }
    }

    @Test
    fun theHolderIsNamedByItsMemberNameElseItsShortId() {
        val holder = ids.getValue("A")
        val named = indicatorOf(ReplicationStatus(AGENT.value, holder, "active", 1u, 9u, 0u), roster(ids.getValue("B"), holder, null))
        assertEquals(AgentReplication(ReplicationIndicator.CaughtUp, "node-A"), named)
        val stranger = ids.getValue("C")
        val unnamed = indicatorOf(ReplicationStatus(AGENT.value, stranger, "active", 1u, 9u, 0u), roster(ids.getValue("B"), holder, null))
        assertEquals(stranger.take(8), unnamed?.holderName)
    }

    @Test
    fun theIndicatorFollowsTheCoreStatusAsItChanges() = runBlocking<Unit> {
        val holder = ids.getValue("A")
        val statuses = MutableStateFlow<ReplicationStatus?>(ReplicationStatus(AGENT.value, holder, "active", 1u, 10u, 3u))
        val node = FakeNode(ids.getValue("B"), holder, statuses)
        val seen = mutableListOf<ReplicationIndicator?>()
        node.agentReplication(AGENT).take(2).collect { replication ->
            seen += replication?.indicator
            statuses.value = ReplicationStatus(AGENT.value, holder, "active", 1u, 13u, 0u)
        }
        assertEquals(listOf<ReplicationIndicator?>(ReplicationIndicator.Behind(3), ReplicationIndicator.CaughtUp), seen)
        assertEquals(1, node.subscriptions, "one core subscription per agent in view")
    }

    @Test
    fun aFailingStreamShowsNothingRatherThanAGuess() = runBlocking<Unit> {
        val node = FakeNode(ids.getValue("B"), ids.getValue("A"), flow<ReplicationStatus?> { error("core stopped") })
        assertEquals(listOf<AgentReplication?>(null), node.agentReplication(AGENT).toList())
    }

    @Test
    fun aHostWithoutANodeShowsNothing() = runBlocking<Unit> {
        assertEquals(null, flowOf<CoreNodeHandle?>(null).agentReplicationSource().of(AGENT).first())
    }

    private fun status(json: JsonObject) = ReplicationStatus(
        agentId = AGENT.value,
        holder = (json.getValue("holder") as? kotlinx.serialization.json.JsonPrimitive)
            ?.takeUnless { it is JsonNull }?.content?.let(ids::getValue),
        state = json.getValue("state").jsonPrimitive.content,
        epoch = 1u,
        localTipSeq = 10u,
        behind = json.getValue("behind").jsonPrimitive.long.toULong(),
    )

    /** The roster this node holds: itself and the holder active with names, the holder's presence as the fixture says. */
    private fun roster(self: String, holder: String?, presence: JsonObject?): ConstellationRoster {
        val members = listOfNotNull(self, holder).distinct().map { id ->
            Member(id, MemberStatus.ACTIVE, null, "node-" + ids.entries.first { it.value == id }.key, listOf("node.replicate"))
        }
        val peers = listOfNotNull(
            presence?.let {
                val lastSeen = it.getValue("last_seen_ms").jsonPrimitive.long.toULong()
                PeerPresence(holder!!, it.getValue("online").jsonPrimitive.boolean, lastSeen)
            },
        )
        return MembershipView("home", null, false, emptyList(), members).toRoster(ca.oculair.baken.data.node.core.CoreNodeId(self), peers)
    }

    private fun expected(json: kotlinx.serialization.json.JsonElement): ReplicationIndicator? {
        val expect = json as? JsonObject ?: return null
        return when (val kind = expect.getValue("kind").jsonPrimitive.content) {
            "caught_up" -> ReplicationIndicator.CaughtUp
            "behind" -> ReplicationIndicator.Behind(expect.getValue("entries").jsonPrimitive.long)
            "holder_offline" -> ReplicationIndicator.HolderOffline(
                Instant.fromEpochMilliseconds(expect.getValue("last_seen_ms").jsonPrimitive.long),
            )
            "held_here" -> ReplicationIndicator.HeldHere
            "moving" -> ReplicationIndicator.Moving
            "no_holder" -> ReplicationIndicator.NoHolder
            else -> error("unknown kind $kind")
        }
    }

    /** A core node with a two-member roster, both online, and [statuses] as its replication stream of every agent. */
    private class FakeNode(
        private val self: String,
        private val holder: String,
        private val statuses: Flow<ReplicationStatus?>,
    ) : CoreNodeHandle by unused() {
        var subscriptions = 0

        override suspend fun address() = PeerAddress(self, emptyList(), null)

        override fun membershipViews(): Flow<MembershipView> = flowOf(
            MembershipView(
                "home", null, false, emptyList(),
                listOf(
                    Member(self, MemberStatus.ACTIVE, null, "phone", listOf("node.replicate")),
                    Member(holder, MemberStatus.ACTIVE, null, "server", listOf("node.replicate")),
                ),
            ),
        )

        override fun presenceViews(): Flow<List<PeerPresence>> = flowOf(listOf(PeerPresence(holder, true, 1uL)))

        override fun heldAgentViews(): Flow<List<CatalogHolding>> = flowOf(emptyList())

        override fun replication(agent: AgentId): Flow<ReplicationStatus?> {
            subscriptions++
            return statuses
        }
    }

    private companion object {
        val AGENT = AgentId("agent-a")

        fun unused(): CoreNodeHandle = Proxy.newProxyInstance(
            CoreNodeHandle::class.java.classLoader,
            arrayOf(CoreNodeHandle::class.java),
        ) { _, method, _ -> error(method.name) } as CoreNodeHandle
    }
}
