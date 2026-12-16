package com.letta.mobile.data.canvas.mounts

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.CanvasId
import com.letta.mobile.data.model.ConversationId
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CanvasMountFileUnicodeTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun escapedLoneSurrogateScopeCannotCollideWithQuestionMarkOnUnrelatedUpdate() = runBlocking<Unit> {
        val root = temp.newFolder()
        writeSidecar(
            root,
            """{"version":1,"conversation_bindings":{"scope-\uD800":"canvas-a","scope-?":"canvas-b"},
                "agent_defaults":{"agent-test":"canvas-c"}}""",
        )
        val bytes = sidecar(root).readBytes()
        val original = decodeMountState(sidecar(root).readText())
        assertEquals(canvasA, original.canvas(CONVERSATION_BINDINGS, "scope-\uD800"))
        assertEquals(canvasB, original.canvas(CONVERSATION_BINDINGS, "scope-?"))
        val stages = mutableListOf<CanvasMountWriteStage>()
        val service = FileCanvasMountAuthority(CanvasMountFileStore(root) { stages += it }, TestMountAccess())

        assertFailsWith<IOException> { service.setDefault(agent, canvasA) }

        assertContentEquals(bytes, sidecar(root).readBytes())
        assertTrue(stages.isEmpty(), "Malformed state must fail before temporary contents are written")
    }

    @Test
    fun loneSurrogatesInEitherStoredTableRejectWithoutChangingBytes() = runBlocking<Unit> {
        val fields = listOf(
            """"conversation_bindings":{"scope-\uDC00":"canvas-a"},"agent_defaults":{}""",
            """"conversation_bindings":{"other":"canvas-\uD800"},"agent_defaults":{}""",
            """"conversation_bindings":{},"agent_defaults":{"agent-\uD800":"canvas-a"}""",
            """"conversation_bindings":{},"agent_defaults":{"other":"canvas-\uDC00"}""",
        )
        assertStoredStateRejected(fields)
    }

    @Test
    fun loneSurrogatesInOpaqueRootTreeRejectWithoutChangingBytes() = runBlocking<Unit> {
        val opaque = listOf(
            """"future":"\uD800"""",
            """"future":"\uDC00"""",
            """"future-\uD800":{"unchanged":true}""",
            """"future":{"key-\uDC00":[null,17]}""",
            """"future":[null,{"nested":["\uD800x"]}]""",
            """"future":{"nested":"\uDC00\uD800"}""",
        ).map { """"conversation_bindings":{},"agent_defaults":{},$it""" }
        assertStoredStateRejected(opaque)
    }

    private suspend fun assertStoredStateRejected(entries: List<String>) {
        for (entry in entries) {
            val root = temp.newFolder()
            writeSidecar(root, """{"version":1,$entry}""")
            val bytes = sidecar(root).readBytes()
            val stages = mutableListOf<CanvasMountWriteStage>()
            val service = FileCanvasMountAuthority(CanvasMountFileStore(root) { stages += it }, TestMountAccess())

            assertFailsWith<IOException>(entry) { service.setDefault(agent, canvasB) }
            assertContentEquals(bytes, sidecar(root).readBytes(), entry)
            assertFailsWith<IOException>(entry) { service.readBinding(conversation) }
            assertTrue(stages.isEmpty(), entry)
        }
    }

    @Test
    fun malformedIncomingIdentitiesFailBeforeTemporaryFileCreation() = runBlocking<Unit> {
        val root = temp.newFolder()
        FileCanvasMountAuthority(root, TestMountAccess()).setDefault(agent, canvasC)
        val bytes = sidecar(root).readBytes()
        val files = sidecar(root).parentFile.list().orEmpty().toSet()
        val stages = mutableListOf<CanvasMountWriteStage>()
        val service = FileCanvasMountAuthority(CanvasMountFileStore(root) { stages += it }, TestMountAccess())

        assertFailsWith<IOException> { service.bindIfAbsent(ConversationId("scope-\uD800"), canvasA) }
        assertFailsWith<IOException> { service.replaceBinding(conversation, CanvasId("canvas-\uDC00")) }
        assertFailsWith<IOException> { service.setDefault(AgentId("agent-\uD800"), canvasA) }
        assertFailsWith<IOException> { service.setDefault(agent, CanvasId("canvas-\uD800")) }

        assertContentEquals(bytes, sidecar(root).readBytes())
        assertEquals(files, sidecar(root).parentFile.list().orEmpty().toSet())
        assertTrue(stages.isEmpty())
    }

    @Test
    fun validSurrogatePairsRoundTripInIdentitiesAndOpaqueTree() = runBlocking<Unit> {
        val root = temp.newFolder()
        writeSidecar(
            root,
            """{"version":1,"conversation_bindings":{"scope-\uD83D\uDE80":"canvas-\uD83D\uDE80"},
                "agent_defaults":{"agent-\uD83D\uDE80":"default-\uD83D\uDE80"},
                "future-\uD83D\uDE80":{"key-\uD83D\uDE80":["\uD83D\uDE80",null]}}""",
        )
        val original = decodeMountState(sidecar(root).readText())
        val unicode = "\uD83D\uDE80"
        val service = FileCanvasMountAuthority(root, TestMountAccess())
        assertEquals(CanvasId("canvas-$unicode"), service.readBinding(ConversationId("scope-$unicode")))
        assertEquals(CanvasId("default-$unicode"), service.readDefault(AgentId("agent-$unicode")))
        service.setDefault(agent, canvasC)
        service.bindIfAbsent(ConversationId("new-$unicode"), CanvasId("new-canvas-$unicode"))
        service.setDefault(AgentId("new-agent-$unicode"), CanvasId("new-default-$unicode"))
        val reopened = FileCanvasMountAuthority(root, TestMountAccess())
        assertEquals(CanvasId("canvas-$unicode"), reopened.readBinding(ConversationId("scope-$unicode")))
        assertEquals(CanvasId("default-$unicode"), reopened.readDefault(AgentId("agent-$unicode")))
        assertEquals(CanvasId("new-canvas-$unicode"), reopened.readBinding(ConversationId("new-$unicode")))
        assertEquals(CanvasId("new-default-$unicode"), reopened.readDefault(AgentId("new-agent-$unicode")))
        assertEquals(original["future-$unicode"], decodeMountState(sidecar(root).readText())["future-$unicode"])
    }
}
