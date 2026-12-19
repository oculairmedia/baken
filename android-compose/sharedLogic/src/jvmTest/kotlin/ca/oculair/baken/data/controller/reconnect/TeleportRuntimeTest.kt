package ca.oculair.baken.data.controller.reconnect

import ca.oculair.baken.data.teleport.TeleportCase
import ca.oculair.baken.data.teleport.TeleportContract
import ca.oculair.baken.data.teleport.TeleportFailed
import ca.oculair.baken.data.teleport.TeleportFixture
import ca.oculair.baken.data.teleport.TeleportReady
import ca.oculair.baken.data.teleport.TeleportRequest
import ca.oculair.baken.data.teleport.TeleportSource
import ca.oculair.baken.data.teleport.TeleportWire
import ca.oculair.baken.data.teleport.TeleportWriter
import ca.oculair.baken.data.teleport.text
import ca.oculair.baken.data.transport.appserver.AppServerChannel
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerConnectionState
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerTransport
import ca.oculair.baken.data.transport.appserver.DefaultAppServerClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

class TeleportRuntimeTest {
    private val requestFrame = TeleportContract.frame(TeleportCase.REQUEST_TO_NODE)
    private val request = TeleportWire.decodeCommand(requestFrame.toString()) as TeleportRequest
    private val active = TeleportContract.frame(TeleportCase.READY_ACTIVE_TURN)
    private val ready = TeleportWire.json.decodeFromJsonElement(TeleportReady.serializer(), active)
    private val continuation = TeleportContract.frame(TeleportCase.CONTINUE_WITH_CONTINUATION)
    private val source = continuation.getValue("payload").jsonObject.getValue("source").jsonObject

    @Test
    fun sourceHearsImmediateUnknownReadyOnlyOnTheRightControlLaneScopeAndGeneration() = runTest {
        val socket = RuntimeSocket()
        val refusal = TeleportContract.frame(TeleportCase.READY_REFUSED)
        assertIs<AppServerInboundFrame.Unknown>(AppServerProtocol.decodeFrame(active.toString()).frame)
        socket.reply = {
            emit(refusal, channel = AppServerChannel.Stream)
            emit(refusal, generation = 9L)
            emit(refusal.changed("teleport_id", "other"))
            for (field in listOf("agent_id", "conversation_id", "acting_user_id")) {
                emit(JsonObject(refusal + ("runtime" to refusal.getValue("runtime").jsonObject.changed(field, "other"))))
            }
            emit(active)
        }
        assertEquals(ready, socket.runtime().request(request))
        assertEquals(requestFrame - "request_id", socket.sent.single() - "request_id")
        assertNotEquals(request.requestId, socket.sent.single().text("request_id"))
        assertEquals(0, socket.controlFrames.subscriptionCount.value)
    }

    @Test
    fun targetPreArmsBeforeContinuingWithExactOpaquePreferencesApprovalsAndTerminalConsumers() = runTest {
        val socket = RuntimeSocket()
        val supplied = ready.copy(
            clientPreferences = ready.clientPreferences.changed("future_setting", "opaque"),
            continuation = requireNotNull(ready.continuation).changed("future_state", "opaque"),
        )
        socket.reply = { command ->
            val arm = command.text("type") == "runtime_start"
            val refusal = response(command, arm, false)
            emit(refusal.changed("request_id", "other"))
            emit(refusal.changed("teleport_id", "other"))
            emit(JsonObject(refusal + ("runtime" to active.getValue("runtime").jsonObject.changed("conversation_id", "other"))))
            emit(response(command, arm, true), generation = null)
        }
        val admitted = requireNotNull(socket.continueTurn(supplied))
        assertEquals(listOf("runtime_start", "input"), socket.sent.map { it.text("type") })
        val (start, input) = socket.sent
        assertEquals(request.teleportId, start.text("teleport_id"))
        assertEquals(request.runtime.agentId, start.text("agent_id"))
        assertEquals(request.runtime.conversationId, start.text("conversation_id"))
        assertEquals(ready.mode, start.text("mode"))
        assertNotEquals(start.text("request_id"), input.text("request_id"))
        assertEquals(continuation["runtime"], input["runtime"])
        val expected = continuation.getValue("payload").jsonObject + mapOf(
            "client_preferences" to supplied.clientPreferences,
            "continuation" to requireNotNull(supplied.continuation),
        )
        val actual = input.getValue("payload").jsonObject
        assertEquals(JsonObject(expected), actual)
        assertEquals(actual.toString(), admitted)
        assertEquals(supplied.continuation.toString(), actual.getValue("continuation").toString())
        assertEquals(supplied.clientPreferences.toString(), actual.getValue("client_preferences").toString())
    }

    @Test
    fun neverPreArmsForAnUnrelatedOrMalformedReady() = runTest {
        val socket = RuntimeSocket()
        fun malformed(fields: String) = ready.copy(continuation = TeleportWire.json.parseToJsonElement(fields).jsonObject)
        val invalid = listOf(
            malformed("""{"approvals":[null]}"""),
            malformed("""{"approvals":[],"terminal_consumer_ids":"id"}"""),
            malformed("""{"approvals":[],"terminal_consumer_ids":[42]}"""),
            ready.copy(teleportId = "other"),
            ready.copy(runtime = ready.runtime.copy(actingUserId = "other")),
            ready.copy(runtime = ready.runtime.copy(agentId = "other")),
            ready.copy(runtime = ready.runtime.copy(conversationId = "other")),
            ready.copy(continuation = JsonObject(emptyMap())),
            ready.copy(success = false),
        )
        invalid.forEach { assertFailsWith<IllegalArgumentException> { socket.continueTurn(it) } }
        assertTrue(socket.sent.isEmpty())
    }

    @Test
    fun refusalStopsAtTheRejectedStepAndMissingAdmissionNeverResends() = runTest {
        val denied = RuntimeSocket()
        denied.reply = { command -> emit(response(command, arm = true, accepted = false)) }
        assertNull(denied.continueTurn(ready))
        assertEquals("runtime_start", denied.sent.single().text("type"))

        val refused = RuntimeSocket()
        refused.reply = { command ->
            val arm = command.text("type") == "runtime_start"
            emit(response(command, arm, accepted = arm))
        }
        assertNull(refused.continueTurn(ready))
        assertEquals(listOf("runtime_start", "input"), refused.sent.map { it.text("type") })

        val missing = RuntimeSocket()
        missing.reply = { command ->
            if (command.text("type") == "runtime_start") emit(response(command, arm = true, accepted = true))
        }
        assertFailsWith<TimeoutCancellationException> { missing.continueTurn(ready) }
        assertEquals(listOf("runtime_start", "input"), missing.sent.map { it.text("type") })
        assertEquals(0, missing.controlFrames.subscriptionCount.value)
    }

    @Test
    fun sourceTimeoutResumesOnceWithoutInventingAnAcknowledgement() = runTest {
        val socket = RuntimeSocket()
        val failed = socket.runtime().request(request)
        assertFalse(failed.success)
        assertEquals("quiesce_timeout", failed.error)
        assertEquals(listOf("teleport_request", "teleport_failed"), socket.sent.map { it.text("type") })
        val failure = socket.sent.last()
        assertEquals(active["runtime"], failure["runtime"])
        assertEquals(request.teleportId, failure.text("teleport_id"))
        assertFalse("request_id" in failure)
    }

    @Test
    fun requestedFailureRequiresTheMatchingPositiveAck() = runTest {
        val socket = RuntimeSocket()
        val failureFrame = TeleportContract.frame(TeleportCase.FAILED_WITH_REQUEST_ID)
        val failure = TeleportWire.decodeCommand(failureFrame.toString()) as TeleportFailed
        val ack = TeleportContract.cases(TeleportFixture.FAILED_ACK).single().getValue("frame").jsonObject
        socket.reply = {
            emit(ack.changed("request_id", "other"))
            emit(ack.changed("teleport_id", "other"))
            emit(JsonObject(ack + ("accepted" to JsonPrimitive(false))))
            emit(ack)
        }
        val result = socket.runtime().fail(failure)
        assertEquals(failure.requestId, result?.requestId)
        assertEquals(failureFrame, socket.sent.single())
    }

    @Test
    fun admissionCannotFollowAReplacedConnectionOrAnUntrustedClient() = runTest {
        val socket = RuntimeSocket()
        val untrusted = DefaultAppServerClient(socket)
        assertNull(untrusted.teleportRuntime(0L, 1.seconds) { true })
        val state = MutableStateFlow<AppServerConnectionState>(AppServerConnectionState.Ready)
        val generation = AppServerClientGeneration(socket.client, state) { }
        val reconnecting = ReconnectingAppServerClient(connect = { generation })
        assertNull(reconnecting.teleportRuntime(1.seconds) { true })
        val job = reconnecting.start(backgroundScope)
        try {
            reconnecting.state.first { it is ReconnectingClientState.Ready }
            val bound = checkNotNull(reconnecting.teleportRuntime(1.seconds) { true })
            socket.reply = { command ->
                emit(response(command, arm = true, accepted = true))
                state.value = AppServerConnectionState.Failed(terminal = true, reason = null)
            }
            assertFailsWith<IllegalStateException> {
                bound.continueOnTarget(request, ready, TeleportSource(requireNotNull(source.text("device_id")), "source"))
            }
            assertEquals("runtime_start", socket.sent.single().text("type"))
            assertFailsWith<IllegalStateException> { bound.request(request) }
            assertEquals(1, socket.sent.size)
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test
    fun losingProcessOwnershipWithdrawsAQueuedWriteEvenWhenTheSocketIsReady() = runTest {
        val socket = RuntimeSocket()
        val state = MutableStateFlow<AppServerConnectionState>(AppServerConnectionState.Ready)
        val generation = AppServerClientGeneration(socket.client, state) { }
        val reconnecting = ReconnectingAppServerClient(connect = { generation })
        val job = reconnecting.start(backgroundScope)
        try {
            reconnecting.state.first { it is ReconnectingClientState.Ready }
            var owned = true
            val pin = checkNotNull(reconnecting.teleportRuntime(1.seconds) { owned })
            val queued = CompletableDeferred<() -> String?>()
            socket.hold = queued
            val call = async { pin.request(request) }
            val encode = queued.await()
            owned = false
            assertTrue(call.isActive)
            assertNull(encode())
            assertNull(reconnecting.teleportRuntime(1.seconds) { owned })
            assertFailsWith<IllegalStateException> { pin.request(request) }
            call.cancelAndJoin()
            assertTrue(socket.sent.isEmpty())
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test
    fun cancellationWithdrawsTheQueuedWriteAndReleasesTheWaiter() = runTest {
        val socket = RuntimeSocket()
        val queued = CompletableDeferred<() -> String?>()
        socket.hold = queued
        val call = async { socket.runtime().request(request) }
        val encode = queued.await()
        call.cancelAndJoin()
        assertNull(encode())
        assertTrue(socket.sent.isEmpty())
        assertEquals(0, socket.controlFrames.subscriptionCount.value)
    }

    private suspend fun RuntimeSocket.continueTurn(message: TeleportReady): String? =
        runtime().continueOnTarget(
            request,
            message,
            TeleportSource(requireNotNull(source.text("device_id")), requireNotNull(source.text("connection_name"))),
        )

    private fun response(command: JsonObject, arm: Boolean, accepted: Boolean) = buildJsonObject {
        put("type", if (arm) "runtime_start_response" else "input_accepted")
        put("request_id", command.getValue("request_id"))
        put("runtime", active.getValue("runtime"))
        put(if (arm) "success" else "accepted", accepted)
    }

    private fun JsonObject.changed(field: String, value: String) = JsonObject(this + (field to JsonPrimitive(value)))

    private class RuntimeSocket : AppServerTransport, TeleportWriter {
        override val controlFrames = MutableSharedFlow<AppServerReceivedFrame>()
        override val streamFrames = MutableSharedFlow<AppServerReceivedFrame>()
        val client = DefaultAppServerClient(this, vouchesForRuntimeScope = true)
        val sent = mutableListOf<JsonObject>()
        var reply: suspend RuntimeSocket.(JsonObject) -> Unit = { }
        var hold: CompletableDeferred<() -> String?>? = null

        fun runtime() = checkNotNull(client.teleportRuntime(0L, 1.seconds) { true })

        override suspend fun sendControl(command: AppServerCommand): Unit = error("Unexpected ordinary command")

        override suspend fun enqueueTeleport(encode: () -> String?) {
            hold?.let {
                it.complete(encode)
                return
            }
            val command = TeleportWire.json.parseToJsonElement(checkNotNull(encode())).jsonObject
            sent += command
            reply(this, command)
        }

        suspend fun emit(frame: JsonObject, generation: Long? = 0L, channel: AppServerChannel = AppServerChannel.Control) {
            val received = AppServerProtocol.decodeFrame(frame.toString(), channel)
            controlFrames.emit(received.copy(connectionGeneration = generation))
        }
    }
}
