package com.letta.mobile.data.canvas.mounts

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.CanvasId
import com.letta.mobile.data.model.ConversationId
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking

internal val agent = AgentId("agent-test")
internal val conversation = ConversationId("conversation-test")
internal val canvasA = CanvasId("canvas-a")
internal val canvasB = CanvasId("canvas-b")
internal val canvasC = CanvasId("canvas-c")

/** Test-only authorization; production deliberately has no such implementation. */
internal class TestMountAccess : CanvasMountAccessPolicy {
    @Volatile var available = true
    @Volatile var scopesAllowed = true
    @Volatile var deniedCanvases: Set<CanvasId> = emptySet()

    override suspend fun requireConversationAccess(conversationId: ConversationId) = requireScope()
    override suspend fun requireAgentAccess(agentId: AgentId) = requireScope()
    override suspend fun requireCanvasAccess(canvasId: CanvasId) {
        check(available) { "Trusted identity/policy unavailable" }
        if (canvasId in deniedCanvases) throw SecurityException("Canvas denied")
    }

    private fun requireScope() {
        check(available) { "Trusted identity/policy unavailable" }
        if (!scopesAllowed) throw SecurityException("Scope denied")
    }
}

internal fun sidecar(root: File): File = File(root, "meridian/canvas-mounts/v1.json")

internal fun writeSidecar(root: File, text: String) {
    val file = sidecar(root)
    Files.createDirectories(file.parentFile.toPath())
    file.writeText(text)
}

/** Separate JVM exercises OS locks and abrupt process death without any production activation. */
object MountProcessProbe {
    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        val root = File(args[0])
        val access = TestMountAccess()
        when (args[1]) {
            "write" -> {
                // Parent holds the transaction until the probe reaches the actual call.
                File(root, "probe-ready").writeText("ready")
                FileCanvasMountAuthority(root, access).replaceBinding(ConversationId(args[2]), canvasB)
                println("ACK")
            }
            "crash" -> {
                val stage = CanvasMountWriteStage.valueOf(args[2])
                val store = CanvasMountFileStore(root) { if (it == stage) Runtime.getRuntime().halt(73) }
                FileCanvasMountAuthority(store, access).bindIfAbsent(conversation, canvasA)
                error("Crash boundary was not reached")
            }
            else -> error("Unknown probe operation")
        }
    }
}
