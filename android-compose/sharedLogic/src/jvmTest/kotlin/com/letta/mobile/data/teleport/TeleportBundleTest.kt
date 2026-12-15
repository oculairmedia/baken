package com.letta.mobile.data.teleport

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class TeleportBundleTest {
    private val fixture = TeleportContract.case(TeleportCase.BUNDLE_SUBAGENT_TREE).getValue("manifest").jsonObject
    private val bundle = assertNotNull(TeleportBundleManifest.decode(fixture.toString()))
    private val key = bundle.key

    @Test
    fun fixtureRoundTripsThroughThePlannerAndReadsOnlyThePinnedReplicas() = runTest {
        val view = Evidence(bundle)
        val planned = assertNotNull(planTeleportBundle(key, view, 1.seconds))
        assertEquals(fixture, Json.parseToJsonElement(planned.encode()))
        assertTrue(verifyTeleportBundle(key, planned.encode(), view))
        assertEquals(listOf("agent-sub-explore" to 37uL, "agent-sub-review" to 12uL), view.reads)
        assertEquals(listOf("call-bash-7"), planned.pendingApprovalToolCallIds)
        assertTrue(planned.conversations.none { it.conversationId == "conv-c0" })
    }

    @Test
    fun onlyResolvedSubagentEdgesExpandBreadthFirstAndTheDepthCutIsVisible() = runTest {
        val view = Evidence(bundle)
        view.addChild("conv-z", "agent-z", "conv-c1")
        view.addChild("conv-d3", "agent-d3", "conv-s2")
        view.addChild("conv-d4", "agent-d4", "conv-d3")
        view.link("agent-linked")
        view.addChild("conv-other", "agent-other", "conv-c0")
        val plan = assertNotNull(planTeleportBundle(key, view, 1.seconds))
        assertEquals(listOf("conv-c1", "conv-s1", "conv-z", "conv-s2", "conv-d3"), plan.conversations.map { it.conversationId })
        assertEquals(listOf(0, 1, 1, 2, 3), plan.conversations.map { it.depth })
        assertEquals(TeleportClosure(3, truncated = true), plan.closure)
        assertEquals("agent-linked", plan.relatedAgents.single { it.relation == TeleportRelation.LINKED }.agentId)
        assertEquals(listOf("agent-sub-explore", "agent-z", "agent-linked"), plan.relatedAgents.take(3).map { it.agentId })
        assertTrue(verifyTeleportBundle(key, plan.encode(), view))
        assertTrue(view.reads.none { it.first in setOf("agent-d4", "agent-other") })
        assertFalse(verifyTeleportBundle(key, plan.copy(closure = TeleportClosure(3, false)).encode(), view))
    }

    @Test
    fun aRunningChildFinishesBeforeCaptureAndItsFinalStateIsUsed() = runTest {
        val view = Evidence(bundle)
        view.running("conv-s1")
        view.onDrain = {
            view.finished("conv-s1")
            view.addChild("conv-late", "agent-late", "conv-s1")
            view.running("conv-late")
            view.onDrain = { view.finished("conv-late") }
        }
        val plan = assertNotNull(planTeleportBundle(key, view, 2.seconds))
        assertEquals(listOf("conv-s1", "conv-late"), view.waits)
        assertEquals(1, view.captures)
        assertEquals(FINAL_HASH, plan.conversations.single { it.conversationId == "conv-s1" }.sha256)
        assertEquals(FINAL_HASH, plan.conversations.single { it.conversationId == "conv-late" }.sha256)
    }

    @Test
    fun timeoutOrAnUnconfirmedDrainNeverProducesACheckpoint() = runTest {
        val view = Evidence(bundle)
        view.running("conv-s1")
        view.onDrain = { delay(2.seconds) }
        assertNull(planTeleportBundle(key, view, 1.seconds))
        view.onDrain = {}
        assertNull(planTeleportBundle(key, view, 1.seconds))
        assertEquals(0, view.captures)
    }

    @Test
    fun missingCheckpointOrWrongSequenceOwnerOrTranscriptBlocksVerify() = runTest {
        val view = Evidence(bundle)
        val agent = bundle.relatedAgents.first().agentId
        val good = view.replicas.getValue(agent)
        view.verified = false
        assertFalse(verifyTeleportBundle(key, fixture.toString(), view))
        view.verified = true
        for (bad in listOf(
            good.copy(logSeq = good.logSeq + 1uL),
            good.copy(agentId = "foreign"),
            good.copy(transcripts = emptyMap()),
            good.copy(memfs = good.memfs.copy(files = emptyList())),
            good.copy(memfs = good.memfs.copy(head = "0".repeat(40))),
        )) {
            view.replicas[agent] = bad
            assertFalse(verifyTeleportBundle(key, fixture.toString(), view))
        }
        view.replicas.remove(agent)
        assertFalse(verifyTeleportBundle(key, fixture.toString(), view))
        assertNull(planTeleportBundle(key, view, 1.seconds))
    }

    @Test
    fun onlyDisplayHintsCanChangeWithoutInvalidatingTheManifest() = runTest {
        val view = Evidence(bundle)
        val rows = bundle.conversations
        val hints = rows.map { it.copy(messageCount = 0, lastMessageId = null) }
        assertTrue(verifyTeleportBundle(key, bundle.copy(conversations = hints).encode(), view))
        val file = bundle.memfs.files.first().copy(sha256 = FINAL_HASH)
        val foreign = bundle.relatedAgents.first().copy(agentId = "foreign")
        val mismatches = listOf(
            bundle.copy(teleportId = "different"),
            bundle.copy(conversationId = "conv-c0"),
            bundle.copy(conversations = rows.dropLast(1)),
            bundle.copy(conversations = rows.drop(1) + rows.first().copy(sha256 = FINAL_HASH)),
            bundle.copy(conversations = rows.dropLast(1) + rows.last().copy(parentConversationId = "conv-c1")),
            bundle.copy(conversations = rows.dropLast(1) + rows.last().copy(sha256 = FINAL_HASH)),
            bundle.copy(relatedAgents = bundle.relatedAgents + foreign),
            bundle.copy(relatedAgents = bundle.relatedAgents.drop(1)),
            bundle.copy(memfs = bundle.memfs.copy(files = listOf(file) + bundle.memfs.files.drop(1))),
            bundle.copy(pendingApprovalToolCallIds = emptyList()),
        )
        for (candidate in mismatches) assertFalse(verifyTeleportBundle(key, candidate.encode(), view))
        assertFalse(verifyTeleportBundle(key, "{", view))
        assertTrue(view.reads.none { it.first == "foreign" })
    }

    @Test
    fun gitBlobDigestUsesRawBytesAndTraversalOrDuplicatePathsAreRejected() = runTest {
        val file = TeleportMemoryFile.fromBlob("system/persona.md", "abc".encodeToByteArray())
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", file.sha256)
        val view = Evidence(bundle)
        for (files in listOf(listOf(file, file), listOf(file.copy(path = "system/../secret")), listOf(file.copy(path = "work/a")))) {
            view.snapshot = view.snapshot.copy(memfs = bundle.memfs.copy(files = files))
            assertNull(planTeleportBundle(key, view, 1.seconds))
        }
    }

    @Test
    fun typedCatalogViewRejectsWrongIdentityAndUnknownChildStatus() {
        val json = """
            {"status":"agent","header":{"schema":"baken.catalog.agent/1"},"agentId":"agent-a1",
             "conversations":{
              "conv-c1":{"id":"conv-c1","agentId":"agent-a1","parentId":null,"kind":"root",
                "orphan":false,"status":null,"deletedAtMs":null},
              "child":{"id":"child","agentId":"sub","parentId":"conv-c1","kind":"subagent",
                "orphan":false,"status":"running","deletedAtMs":null}
             },"subagentLinks":{"sub":"conv-c1"},"violations":[]}
        """.trimIndent()
        assertNull(TeleportSessionTree.fromCatalog("another", json))
        val tree = assertNotNull(TeleportSessionTree.fromCatalog(key.agentId, json))
        assertEquals(setOf(TeleportRuntimeScope("sub", "child")), tree.select(key)?.running)
        val unknown = assertNotNull(TeleportSessionTree.fromCatalog(key.agentId, json.replace("running", "unknown")))
        assertNull(unknown.select(key))
        assertNull(tree.copy(conversations = tree.conversations - "child").select(key))
        val root = tree.conversations.getValue("conv-c1")
        val cyclic = root.copy(kind = "subagent", parentId = "child", status = "done")
        assertNull(tree.copy(conversations = tree.conversations + (root.id to cyclic)).select(key))
    }
}

private val FINAL_HASH = "f".repeat(64)

private fun TeleportConversation.transcript() = TeleportTranscript(sha256, messageCount, lastMessageId)

/** Independent source and target reads, with sequence requests recorded separately from the response. */
private class Evidence(private val fixture: TeleportBundleManifest) : TeleportBundleSource, TeleportBundleTarget {
    private val rows = fixture.conversations.associate { row ->
        val primary = row.depth == 0
        row.conversationId to TeleportSession(
            row.conversationId, row.agentId, row.parentConversationId, if (primary) "root" else "subagent",
            if (primary) null else "done", orphan = false, deletedAtMs = null,
        )
    } + ("conv-c0" to TeleportSession("conv-c0", fixture.agentId, null, "root", null, false, null))
    private val header = JsonObject(mapOf("schema" to JsonPrimitive("baken.catalog.agent/1")))
    var snapshot = TeleportCheckpoint(
        fixture.key, TeleportSessionTree("agent", header, fixture.agentId, rows, emptyMap(), emptyList()),
        fixture.memfs, fixture.conversations.first().transcript(), emptySet(), fixture.pendingApprovalToolCallIds,
    )
    val replicas = fixture.relatedAgents.associate { agent ->
        val transcripts = fixture.conversations.filter { it.agentId == agent.agentId }
            .associate { it.conversationId to it.transcript() }
        agent.agentId to TeleportReplica(agent.agentId, agent.logSeq, agent.memfs, transcripts)
    }.toMutableMap()
    val reads = mutableListOf<Pair<String, ULong>>()
    val waits = mutableListOf<String>()
    var captures = 0
    var verified = true
    var onDrain: suspend () -> Unit = {}

    private fun put(node: TeleportSession) {
        snapshot = snapshot.copy(tree = snapshot.tree.copy(conversations = snapshot.tree.conversations + (node.id to node)))
    }

    fun addChild(id: String, agent: String, parent: String) {
        put(TeleportSession(id, agent, parent, "subagent", "done", false, null))
        val transcript = fixture.conversations.last().transcript()
        replicas[agent] = TeleportReplica(agent, 42uL, fixture.memfs, mapOf(id to transcript))
    }

    fun link(agent: String) {
        snapshot = snapshot.copy(linkedAgentIds = setOf(agent))
        replicas[agent] = TeleportReplica(agent, 24uL, fixture.memfs, mapOf("unrelated" to snapshot.transcript))
    }

    fun running(id: String) = put(snapshot.tree.conversations.getValue(id).copy(status = "running"))

    fun finished(id: String) {
        val node = snapshot.tree.conversations.getValue(id)
        put(node.copy(status = "done"))
        val replica = replicas.getValue(node.agentId)
        replicas[node.agentId] = replica.copy(transcripts = mapOf(id to snapshot.transcript.copy(sha256 = FINAL_HASH)))
    }

    override suspend fun sessionTree(key: TeleportKey) = snapshot.tree

    override suspend fun awaitFinished(running: Set<TeleportRuntimeScope>): Boolean {
        waits.addAll(running.map { it.conversationId })
        onDrain()
        return true
    }

    override suspend fun capture(key: TeleportKey, drained: TeleportSessionTree): TeleportCheckpoint {
        captures++
        return snapshot
    }

    override suspend fun atTip(agentId: String) = replicas[agentId]

    override suspend fun verifiedCheckpoint(key: TeleportKey) = snapshot.takeIf { verified }

    override suspend fun atSequence(agentId: String, logSeq: ULong): TeleportReplica? {
        reads.add(agentId to logSeq)
        return replicas[agentId]
    }
}
