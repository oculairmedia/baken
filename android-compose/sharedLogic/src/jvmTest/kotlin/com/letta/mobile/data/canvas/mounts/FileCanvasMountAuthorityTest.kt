package com.letta.mobile.data.canvas.mounts

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.CanvasId
import com.letta.mobile.data.model.ConversationId
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull

class FileCanvasMountAuthorityTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun concurrentInstancesRetainIndependentWrites() = runBlocking<Unit> {
        val root = temp.newFolder()
        val first = FileCanvasMountAuthority(root, TestMountAccess())
        val second = FileCanvasMountAuthority(root, TestMountAccess())
        val start = CompletableDeferred<Unit>()
        val writes = (0 until 12).map { index ->
            async(Dispatchers.Default) {
                start.await()
                val service = if (index % 2 == 0) first else second
                service.replaceBinding(ConversationId("conversation-$index"), CanvasId("canvas-$index"))
            }
        }
        start.complete(Unit)
        writes.awaitAll()
        val reopened = FileCanvasMountAuthority(root, TestMountAccess())
        for (index in 0 until 12) {
            assertEquals(CanvasId("canvas-$index"), reopened.readBinding(ConversationId("conversation-$index")))
        }
    }

    @Test
    fun concurrentBindReturnsOneDurableWinner() = runBlocking<Unit> {
        val root = temp.newFolder()
        val first = FileCanvasMountAuthority(root, TestMountAccess())
        val second = FileCanvasMountAuthority(root, TestMountAccess())
        val start = CompletableDeferred<Unit>()
        val attempts = listOf(first to canvasA, second to canvasB).map { (service, proposal) ->
            async(Dispatchers.Default) { start.await(); service.bindIfAbsent(conversation, proposal) }
        }
        start.complete(Unit)
        val winners = attempts.awaitAll()
        assertEquals(1, winners.toSet().size)
        assertEquals(winners.first(), FileCanvasMountAuthority(root, TestMountAccess()).readBinding(conversation))
    }

    @Test
    fun restartRetainsDefaultAndIndependentOverrides() = runBlocking<Unit> {
        val root = temp.newFolder()
        val original = FileCanvasMountAuthority(root, TestMountAccess())
        val other = ConversationId("conversation-other")
        val semantic = CanvasId("canvas-semantic/opaque-☃")
        original.setDefault(agent, semantic)
        assertEquals(semantic, original.bindIfAbsent(conversation, semantic))
        original.bindIfAbsent(other, semantic)
        original.replaceBinding(other, canvasB)
        original.setDefault(agent, canvasC)
        val reopened = FileCanvasMountAuthority(root, TestMountAccess())
        assertEquals(semantic, reopened.readBinding(conversation))
        assertEquals(canvasB, reopened.readBinding(other))
        assertEquals(canvasC, reopened.readDefault(agent))
        assertNull(reopened.readBinding(ConversationId("unbound")))
        assertEquals(canvasA, reopened.bindIfAbsent(ConversationId("unbound"), canvasA))
    }

    @Test
    fun deniedScopeAndUnavailableIdentityDoNotReadStorage() = runBlocking<Unit> {
        val root = temp.newFolder()
        val policy = TestMountAccess().apply { scopesAllowed = false }
        val service = FileCanvasMountAuthority(root, policy)
        assertFailsWith<SecurityException> { service.readBinding(conversation) }
        assertFailsWith<SecurityException> { service.setDefault(agent, canvasA) }
        assertFalse(sidecar(root).parentFile.exists())
        policy.available = false
        assertFailsWith<IllegalStateException> { service.readDefault(agent) }
        assertFalse(sidecar(root).parentFile.exists())
    }

    @Test
    fun deniedTargetAndWinnerNeverReadAsAbsentOrOverwrite() = runBlocking<Unit> {
        val root = temp.newFolder()
        val policy = TestMountAccess()
        val service = FileCanvasMountAuthority(root, policy)
        service.bindIfAbsent(conversation, canvasA)
        service.setDefault(agent, canvasA)
        val before = sidecar(root).readText()
        policy.deniedCanvases = setOf(canvasA)
        assertFailsWith<SecurityException> { service.readBinding(conversation) }
        assertFailsWith<SecurityException> { service.readDefault(agent) }
        assertFailsWith<SecurityException> { service.bindIfAbsent(conversation, canvasB) }
        assertFailsWith<SecurityException> { service.replaceBinding(conversation, canvasA) }
        assertFailsWith<SecurityException> { service.setDefault(agent, canvasA) }
        assertEquals(before, sidecar(root).readText())
        policy.deniedCanvases = setOf(canvasB)
        assertFailsWith<SecurityException> { service.bindIfAbsent(conversation, canvasB) }
        assertEquals(before, sidecar(root).readText())
    }

    @Test
    fun separateServicePolicyCannotReadOrReplaceAnInaccessibleBindWinner() = runBlocking<Unit> {
        val root = temp.newFolder()
        val owner = FileCanvasMountAuthority(root, TestMountAccess())
        owner.bindIfAbsent(conversation, canvasA)
        owner.setDefault(agent, canvasA)
        val bytes = sidecar(root).readBytes()
        val otherAccess = TestMountAccess().apply { deniedCanvases = setOf(canvasA) }
        val other = FileCanvasMountAuthority(root, otherAccess)

        assertFailsWith<SecurityException> { other.readBinding(conversation) }
        assertFailsWith<SecurityException> { other.readDefault(agent) }
        assertFailsWith<SecurityException> { other.bindIfAbsent(conversation, canvasB) }
        assertContentEquals(bytes, sidecar(root).readBytes())
        assertEquals(canvasA, owner.readBinding(conversation))
        assertEquals(canvasA, owner.readDefault(agent))
    }

    @Test
    fun scopeRevokedWhileReadWaitsCannotReturnAnAuthorizedAbsence() = runBlocking<Unit> {
        for (readDefault in listOf(false, true)) {
            val root = temp.newFolder()
            val locked = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val owner = FileCanvasMountAuthority(
                CanvasMountFileStore(root) {
                    if (it == CanvasMountWriteStage.AFTER_FILE_FORCE) {
                        locked.complete(Unit)
                        release.await()
                    }
                },
                TestMountAccess(),
            )
            val write = async(Dispatchers.Default) { owner.replaceBinding(conversation, canvasA) }
            try {
                withTimeout(5_000) { locked.await() }
                val admitted = CompletableDeferred<Unit>()
                val access = TestMountAccess()
                val readerAccess = object : CanvasMountAccessPolicy by access {
                    override suspend fun requireConversationAccess(conversationId: ConversationId) {
                        access.requireConversationAccess(conversationId)
                        admitted.complete(Unit)
                    }

                    override suspend fun requireAgentAccess(agentId: AgentId) {
                        access.requireAgentAccess(agentId)
                        admitted.complete(Unit)
                    }
                }
                val reader = FileCanvasMountAuthority(root, readerAccess)
                val read = async(Dispatchers.Default) {
                    runCatching {
                        if (readDefault) reader.readDefault(agent) else reader.readBinding(ConversationId("absent"))
                    }
                }
                withTimeout(5_000) { admitted.await() }
                assertFalse(read.isCompleted, "Read must wait behind the other service's transaction")
                access.scopesAllowed = false
                release.complete(Unit)
                withTimeout(5_000) { write.await() }
                assertIs<SecurityException>(withTimeout(5_000) { read.await() }.exceptionOrNull())
                val allowed = FileCanvasMountAuthority(root, TestMountAccess())
                assertNull(allowed.readDefault(agent))
                assertNull(allowed.readBinding(ConversationId("absent")))
            } finally {
                release.complete(Unit)
            }
        }
    }

    @Test
    fun revocationAtReplaceBoundaryPreventsMutation() = runBlocking<Unit> {
        val root = temp.newFolder()
        val policy = TestMountAccess()
        val service = FileCanvasMountAuthority(
            CanvasMountFileStore(root) {
                if (it == CanvasMountWriteStage.BEFORE_REPLACE) policy.scopesAllowed = false
            },
            policy,
        )
        assertFailsWith<SecurityException> { service.bindIfAbsent(conversation, canvasA) }
        assertFalse(sidecar(root).exists())
        policy.scopesAllowed = true
        assertNull(FileCanvasMountAuthority(root, policy).readBinding(conversation))
    }

    @Test
    fun revocationAfterDurabilityNeverReturnsAcknowledgment() = runBlocking<Unit> {
        val root = temp.newFolder()
        val policy = TestMountAccess()
        val service = FileCanvasMountAuthority(
            CanvasMountFileStore(root) {
                if (it == CanvasMountWriteStage.AFTER_DIRECTORY_FORCE) policy.deniedCanvases = setOf(canvasA)
            },
            policy,
        )
        assertFailsWith<SecurityException> { service.bindIfAbsent(conversation, canvasA) }
        assertFailsWith<SecurityException> { service.readBinding(conversation) }
        assertEquals(canvasA, FileCanvasMountAuthority(root, TestMountAccess()).readBinding(conversation))
    }

    @Test
    fun corruptAndUnsupportedFilesFailWithoutResettingEitherTable() = runBlocking<Unit> {
        val invalid = listOf(
            "", "{", "[]", "null",
            """{"version":2,"conversation_bindings":{},"agent_defaults":{}}""",
            """{"version":"1","conversation_bindings":{},"agent_defaults":{}}""",
            """{"version":1.0,"conversation_bindings":{},"agent_defaults":{}}""",
            """{"conversation_bindings":{},"agent_defaults":{}}""",
            """{"version":1,"conversation_bindings":{}}""",
            """{"version":1,"conversation_bindings":[],"agent_defaults":{}}""",
            """{"version":1,"conversation_bindings":{"unrelated":null},"agent_defaults":{}}""",
            """{"version":1,"conversation_bindings":{},"agent_defaults":{"unrelated":{}}}""",
            """{"version":1,"conversation_bindings":{"":"canvas-a"},"agent_defaults":{}}""",
            """{"version":1,"conversation_bindings":{},"agent_defaults":{"agent":" "}}""",
        )
        for (text in invalid) {
            val root = temp.newFolder()
            writeSidecar(root, text)
            val service = FileCanvasMountAuthority(root, TestMountAccess())
            assertFailsWith<IOException>(text) { service.readBinding(conversation) }
            assertFailsWith<IOException>(text) { service.setDefault(agent, canvasA) }
            assertEquals(text, sidecar(root).readText())
        }
    }

    @Test
    fun unknownRootDataAndUnrelatedMapEntriesSurviveEachMutation() = runBlocking<Unit> {
        val root = temp.newFolder()
        writeSidecar(
            root,
            """{"version":1,"conversation_bindings":{"foreign-conversation":"opaque-canvas"},
                "agent_defaults":{"foreign-agent":"opaque-default"},
                "future":{"nested":[null,{"unknown":17}]},"futureFlag":true}""",
        )
        val original = decodeMountState(sidecar(root).readText())
        val service = FileCanvasMountAuthority(root, TestMountAccess())
        service.bindIfAbsent(conversation, canvasA)
        service.replaceBinding(conversation, canvasB)
        service.setDefault(agent, canvasC)
        val updated = decodeMountState(sidecar(root).readText())
        assertEquals(original["future"], updated["future"])
        assertEquals(original["futureFlag"], updated["futureFlag"])
        assertEquals(CanvasId("opaque-canvas"), updated.canvas(CONVERSATION_BINDINGS, "foreign-conversation"))
        assertEquals(CanvasId("opaque-default"), updated.canvas(AGENT_DEFAULTS, "foreign-agent"))
        assertEquals(canvasB, service.readBinding(conversation))
        assertEquals(canvasC, service.readDefault(agent))
    }

    @Test
    fun absentFileIsAnAuthorizedAbsenceAndOtherIoErrorsAreNot() = runBlocking<Unit> {
        val root = temp.newFolder()
        val service = FileCanvasMountAuthority(root, TestMountAccess())
        assertNull(service.readDefault(agent))
        assertNull(service.readBinding(conversation))
        assertFalse(sidecar(root).exists())
        sidecar(root).mkdir()
        assertFailsWith<IOException> { service.readBinding(conversation) }
        assertFailsWith<IOException> { service.bindIfAbsent(conversation, canvasA) }
    }

    @Test
    fun malformedUtf8IsNotReplacedWithADifferentSemanticIdentity() = runBlocking<Unit> {
        val root = temp.newFolder()
        writeSidecar(root, "")
        val bytes = """{"version":1,"conversation_bindings":{"other":"""".toByteArray() +
            byteArrayOf(0xc3.toByte(), 0x28) + """"},"agent_defaults":{}}""".toByteArray()
        sidecar(root).writeBytes(bytes)
        val service = FileCanvasMountAuthority(root, TestMountAccess())
        assertFailsWith<IOException> { service.readBinding(conversation) }
        assertFailsWith<IOException> { service.setDefault(agent, canvasA) }
        assertContentEquals(bytes, sidecar(root).readBytes())
    }

    @Test
    fun danglingStateSymlinkIsNotAnEmptyTable() = runBlocking<Unit> {
        val root = temp.newFolder()
        writeSidecar(root, "")
        val file = sidecar(root).toPath()
        Files.delete(file)
        Files.createSymbolicLink(file, file.resolveSibling("missing-state"))
        val service = FileCanvasMountAuthority(root, TestMountAccess())
        assertFailsWith<IOException> { service.readBinding(conversation) }
        assertFailsWith<IOException> { service.bindIfAbsent(conversation, canvasA) }
        assertEquals(file.resolveSibling("missing-state"), Files.readSymbolicLink(file))
    }
}
