package com.letta.mobile.data.controller.node.iroh

import com.letta.mobile.data.transport.appserver.AppServerCommand
import com.letta.mobile.data.transport.appserver.AppServerInputMessage
import com.letta.mobile.data.transport.appserver.AppServerInputPayload
import com.letta.mobile.data.transport.appserver.AppServerProtocol
import com.letta.mobile.data.transport.appserver.AppServerRuntimeScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * The draining host refuses new `input` control frames with the retryable `input_accepted`
 * rejection the client's engine maps to a failed send (the same wire shape a busy or upstream
 * rejection uses), and starts no turn for them — while an input on a host that is NOT draining
 * still starts its turn, so the drain gate is the only thing that changed.
 *
 * Driven through a REAL [IrohNodeConnection] over a [FakeNodeWire] (the same protocol code an
 * accepted Iroh peer runs, without QUIC), pre-authenticated the way the endpoint admits an
 * allowlisted peer, with the full control-frame gates (auth, capability) in between.
 */
class IrohNodeConnectionDrainingTest {
    private val peerId = "d".repeat(64)
    private val runtime = AppServerRuntimeScope("agent-drain-conn", "conv-drain-conn")

    private fun inputFrame(requestId: String?): String = AppServerProtocol.json.encodeToString(
        AppServerCommand.serializer(),
        AppServerCommand.Input(
            runtime = runtime,
            payload = AppServerInputPayload.CreateMessage(
                messages = listOf(AppServerInputMessage.userText(text = "drain me", clientMessageId = "cm-conn-drain")),
            ),
            requestId = requestId,
        ),
    )

    @Test
    fun anInputOnADrainingHostIsRefusedAndStartsNoTurn() = runTest {
        val controller = HangingTurnController()
        val turnHost = testTurnHost()
        val wire = serveConnection(peerId, controller, turnHost)

        assertNotNull(turnHost.beginDrain(5.minutes, nowMs = { 0 }), "the drain begins before the input arrives")

        wire.inbound.send(inputFrame(requestId = "req-drain-1"))
        advanceTimeBy(100)
        runCurrent()

        val rejection = assertNotNull(
            wire.outbound.firstOrNull { it.contains("\"input_accepted\"") },
            "the input must be answered with an input_accepted rejection, saw: ${wire.outbound}",
        )
        val frame = AppServerProtocol.json.parseToJsonElement(rejection).jsonObject
        assertEquals("req-drain-1", frame["request_id"]?.jsonPrimitive?.content, "the rejection correlates to the input")
        assertEquals(false, frame["accepted"]?.jsonPrimitive?.boolean, "the input was not accepted")
        assertEquals(
            IrohNodeConnection.SHUTDOWN_DRAIN_INPUT_REJECTION,
            frame["error"]?.jsonPrimitive?.content,
            "the rejection is the retryable draining wording",
        )
        assertEquals(0, turnHost.liveTurnCount, "no turn was started for the refused input")
        assertTrue(controller.commands.isEmpty(), "the controller never saw the refused input")

        wire.inbound.close()
    }

    @Test
    fun inputWithoutRequestIdIsSilentlyRefusedDuringDrain() = runTest {
        val controller = HangingTurnController()
        val host = testTurnHost()
        val wire = serveConnection(peerId, controller, host)
        assertNotNull(host.beginDrain(5.minutes))
        wire.inbound.send(inputFrame(null))
        advanceTimeBy(100)
        runCurrent()
        assertTrue(controller.commands.isEmpty())
        assertEquals(0, host.liveTurnCount)
        assertTrue(wire.outbound.none { it.contains("input_accepted") })
        wire.inbound.close()
    }

    @Test
    fun redeliveryDuringDrainAcknowledgesTheRunningTurn() = runTest {
        val controller = HangingTurnController()
        val host = testTurnHost()
        val wire = serveConnection(peerId, controller, host)
        wire.inbound.send(inputFrame("req-redelivery"))
        advanceTimeBy(100)
        runCurrent()
        assertEquals(1, controller.commands.size)
        assertNotNull(host.beginDrain(5.minutes))
        wire.inbound.send(inputFrame("req-redelivery"))
        advanceTimeBy(100)
        runCurrent()
        val acknowledgements = wire.outbound.filter { it.contains("input_accepted") }
        assertTrue(acknowledgements.any { it.contains("\"accepted\":true") })
        assertTrue(acknowledgements.none { it.contains("\"accepted\":false") })
        assertEquals(1, controller.commands.size)
        controller.releaseTurns.single().complete(Unit)
        wire.inbound.close()
    }

    @Test
    fun anInputOnAHostThatIsNotDrainingStillStartsItsTurn() = runTest {
        val controller = HangingTurnController()
        val turnHost = testTurnHost()
        val wire = serveConnection(peerId, controller, turnHost)

        assertFalse(turnHost.isDraining, "no drain began")
        wire.inbound.send(inputFrame(requestId = "req-live-1"))
        advanceTimeBy(100)
        runCurrent()

        assertEquals(1, turnHost.liveTurnCount, "the input starts its turn when no drain is in progress")
        assertEquals(1, controller.commands.size)
        assertEquals(0, wire.outbound.count { it.contains("\"accepted\":false") }, "no rejection was sent")

        controller.releaseTurns.single().complete(Unit)
        advanceTimeBy(100)
        runCurrent()
        assertEquals(0, turnHost.liveTurnCount, "the turn ends when its controller flow ends")

        wire.inbound.close()
    }
}
