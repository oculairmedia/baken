package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.AGENT
import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.CONVERSATION
import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.RUNTIME_SCOPE
import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.decode
import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.envelope
import ca.oculair.baken.data.model.MessageId
import ca.oculair.baken.data.transport.appserver.turn.AppServerTurnId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

class LifecycleInputBindingTest {
    private val first = AppServerTurnId("first")
    private val next = AppServerTurnId("next")
    private val a = MessageId("a")
    private val b = MessageId("b")

    @Test
    fun supersededInputJoinsAnExistingLease() = runTest {
        assertEquals(listOf(first), endsOfMergedInput(slow = false))
    }

    @Test
    fun mergedInputIsNotTimedOutAsAnObserver() = runTest {
        assertEquals(listOf(first), endsOfMergedInput(slow = true))
    }

    private suspend fun TestScope.endsOfMergedInput(slow: Boolean): List<AppServerTurnId> {
        val rig = Rig(this)
        rig.status(first, listOf(a))
        val phone = rig.input(b, slow)
        if (!slow) rig.registry.claim(Phone(b))
        rig.status(first, listOf(a, b))
        rig.end(first, listOf(a, b))
        advanceTimeBy(100)
        return phone.ends
    }

    @Test fun unnamedEndProtectsALiveSlowSender() = runTest {
        val rig = Rig(this)
        rig.status(first, listOf(a))
        val phone = rig.input(b, slow = true)
        rig.end(first)
        advanceTimeBy(100)
        assertEquals(listOf(first), phone.ends)
    }

    @Test
    fun twoPendingSendersGetOnlyTheirOwnNamedEnds() = runTest {
        assertEquals(listOf(first) to listOf(next), endsOfTwoSenders(named = true))
    }

    @Test
    fun namedEndCorrectsAnUnattributedStart() = runTest {
        assertEquals(listOf(first) to listOf(next), endsOfTwoSenders(named = false))
    }

    /** The ends each of two waiting senders got, when the first start names its input or not. */
    private suspend fun TestScope.endsOfTwoSenders(named: Boolean): Pair<List<AppServerTurnId>, List<AppServerTurnId>> {
        val rig = Rig(this)
        val one = rig.input(a)
        val two = rig.input(b)
        rig.registry.claim(Phone(a))
        rig.registry.claim(Phone(b))
        if (named) rig.status(first, listOf(a)) else rig.status(first)
        rig.end(first, listOf(a))
        rig.status(next, listOf(b))
        rig.end(next, listOf(b))
        runCurrent()
        return one.ends.toList() to two.ends.toList()
    }

    private class Phone(input: MessageId, private val slow: Boolean = false) : ViewerHandle {
        override val connectionId = "peer-${input.value}"
        val ends = mutableListOf<AppServerTurnId>()
        override suspend fun writeFrame(frame: String): Boolean {
            val event = Json.parseToJsonElement(frame).jsonObject
            if (event.text("type") == "turn_finished") {
                if (slow) delay(50)
                ends += AppServerTurnId(requireNotNull(event.text("turn_id")))
            }
            return true
        }
    }

    private class Rig(private val scope: TestScope) {
        val registry = ConnectionRegistry()
        private val host = scope.testTurnHost()
        private val delivery = TurnFanoutDelivery(registry::viewersFor, registry::unregister, observerWriteTimeoutMs = 10)

        suspend fun input(id: MessageId, slow: Boolean = false): Phone {
            val phone = Phone(id, slow)
            registry.register(CONVERSATION.value, phone)
            val fanout = ConversationTurnFanout(CONVERSATION.value, RUNTIME_SCOPE, delivery, phone)
            val started = CompletableDeferred<Unit>()
            scope.backgroundScope.launch {
                host.run(NodeTurn(CONVERSATION.value, id.value, fanout, NoTurnJournal, agentId = AGENT) {
                    started.complete(Unit)
                    kotlinx.coroutines.awaitCancellation()
                })
            }
            started.await()
            return phone
        }

        suspend fun status(turn: AppServerTurnId, inputs: List<MessageId> = emptyList()) {
            val raw = envelope(EnvelopeType.LoopStatus) {
                put("loop_status", buildJsonObject {
                    put("status", "PROCESSING_API_RESPONSE")
                    put("turn_id", turn.value)
                    put("client_message_ids_by_run_id", buildJsonObject {
                        put("run", JsonArray(inputs.map { JsonPrimitive(it.value) }))
                    })
                })
            }
            host.lifecycle.apply(RUNTIME_SCOPE, decode(raw), delivery)
        }

        suspend fun end(turn: AppServerTurnId, inputs: List<MessageId> = emptyList()) {
            val raw = envelope(EnvelopeType.TurnFinished) {
                put("stop_reason", "end_turn")
                put("turn_id", turn.value)
                put("client_message_ids", JsonArray(inputs.map { JsonPrimitive(it.value) }))
            }
            host.lifecycle.apply(RUNTIME_SCOPE, decode(raw), delivery)
        }
    }
}
