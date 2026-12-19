package ca.oculair.baken.cli.commands

import ca.oculair.baken.cli.commands.a2a.notice
import ca.oculair.baken.cli.commands.a2a.runNoticeTurn
import ca.oculair.baken.data.controller.AppServerController
import ca.oculair.baken.data.controller.AppServerControllerState
import ca.oculair.baken.data.controller.CanonicalRuntime
import ca.oculair.baken.data.mailbox.MailboxMessageKey
import ca.oculair.baken.data.messaging.AgentMessageClientId
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.runtime.TurnInputAcknowledgement
import ca.oculair.baken.data.runtime.TurnInputAcknowledgementListener
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerPermissionMode
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.runtime.ConversationId
import ca.oculair.baken.runtime.RuntimeEventDraft
import ca.oculair.baken.runtime.TurnCommand
import ca.oculair.baken.runtime.TurnInput
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** A mailbox notice runs through the controller's tracked turn path, never the raw App Server client. */
class MailboxNoticeTurnTest {
    private val notice = MailboxMessageKey("recipient", "sender", "msg").notice(42)

    @Test
    fun `an accepted notice keeps its engine turn running until the server settles it`() = runBlocking {
        val settle = CompletableDeferred<Unit>()
        val controller = TurnController {
            flow<RuntimeEventDraft> {
                currentCoroutineContext()[TurnInputAcknowledgementListener]?.acknowledge(TurnInputAcknowledgement.Started)
                settle.await()
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

        assertTrue(runNoticeTurn(scope, controller, notice, "conv-1") { true })

        val command = controller.commands.single()
        assertEquals(AgentId("recipient"), command.agentId)
        assertEquals(ConversationId("conv-1"), command.conversationId)
        val input = command.input as TurnInput.UserMessage
        assertEquals(notice.body, input.text)
        assertEquals(AgentMessageClientId.encode("msg", "sender", "recipient"), input.localMessageId)
        // The turn, and with it the engine lease the ledger reads, outlives the acceptance.
        assertEquals(1, controller.running)
        settle.complete(Unit)
        controller.finished.await()
        assertEquals(0, controller.running)
        scope.cancel()
    }

    @Test
    fun `a rejected, refused or failing notice turn delivers nothing`() = runBlocking {
        val host = Job()
        val scope = CoroutineScope(host + Dispatchers.Unconfined)
        val rejected = TurnController {
            flow<RuntimeEventDraft> {
                currentCoroutineContext()[TurnInputAcknowledgementListener]
                    ?.acknowledge(TurnInputAcknowledgement.rejected("busy"))
            }
        }
        // A placement refusal ends the turn before any input is sent, so no acknowledgement arrives.
        val refused = TurnController { emptyFlow() }
        val failing = TurnController { flow<RuntimeEventDraft> { error("turn already active") } }

        assertFalse(runNoticeTurn(scope, rejected, notice, "conv-1") { true })
        assertFalse(runNoticeTurn(scope, refused, notice, "conv-1") { true })
        assertFalse(runNoticeTurn(scope, failing, notice, "conv-1") { true })
        // A failed turn must not take the host scope down with it.
        assertTrue(host.isActive)
        scope.cancel()
    }

    @Test
    fun `placement revoked while the runtime starts sends nothing and leaves the mail pending`() = runBlocking {
        var holdsAgent = true
        val controller = TurnController(onStart = { holdsAgent = false }) {
            flow<RuntimeEventDraft> {
                currentCoroutineContext()[TurnInputAcknowledgementListener]?.acknowledge(TurnInputAcknowledgement.Started)
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

        assertFalse(runNoticeTurn(scope, controller, notice, "conv-1") { holdsAgent })

        assertEquals(1, controller.starts)
        assertTrue(controller.commands.isEmpty())
        scope.cancel()
    }

    @Test
    fun `a runtime bound to another conversation or a failed start sends nothing`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val misbound = TurnController(boundConversation = "conv-other") { emptyFlow() }
        val failedStart = TurnController(onStart = { error("runtime_start failed") }) { emptyFlow() }

        assertFalse(runNoticeTurn(scope, misbound, notice, "conv-1") { true })
        assertFalse(runNoticeTurn(scope, failedStart, notice, "conv-1") { true })

        assertTrue(misbound.commands.isEmpty() && failedStart.commands.isEmpty())
        scope.cancel()
    }

    private class TurnController(
        private val onStart: () -> Unit = {},
        private val boundConversation: String? = null,
        private val turn: (TurnCommand) -> Flow<RuntimeEventDraft>,
    ) : AppServerController {
        val commands = mutableListOf<TurnCommand>()
        var starts = 0
        val finished = CompletableDeferred<Unit>()

        @Volatile
        var running = 0

        override val state: Flow<AppServerControllerState> = emptyFlow()

        override fun runTurn(command: TurnCommand): Flow<RuntimeEventDraft> {
            commands += command
            val inner = turn(command)
            return flow {
                running++
                try {
                    inner.collect { emit(it) }
                } finally {
                    running--
                    finished.complete(Unit)
                }
            }
        }

        override suspend fun startRuntime(
            agentId: AgentId,
            conversationId: ConversationId,
            cwd: String?,
            mode: AppServerPermissionMode?,
            recoverApprovals: Boolean,
            forceDeviceStatus: Boolean,
        ): CanonicalRuntime {
            starts++
            onStart()
            return CanonicalRuntime(AppServerRuntimeScope(agentId.value, boundConversation ?: conversationId.value))
        }

        override suspend fun sync(
            runtime: AppServerRuntimeScope,
            recoverApprovals: Boolean,
            forceDeviceStatus: Boolean,
            resumeInterruptedTurn: Boolean,
        ): AppServerInboundFrame.SyncResponse = error("not used")

        override suspend fun abort(runtime: AppServerRuntimeScope, runId: String?): AppServerInboundFrame.AbortMessageResponse =
            error("not used")
    }
}
