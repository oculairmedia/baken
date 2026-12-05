package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.controller.node.iroh.errors.AdminRpcClientError
import com.letta.mobile.data.controller.node.iroh.AdminRpcRequestContext
import com.letta.mobile.data.controller.node.iroh.AdminRpcRouter
import com.letta.mobile.data.controller.node.iroh.IrohPeerCapabilities
import com.letta.mobile.data.controller.node.iroh.adminError
import com.letta.mobile.data.controller.node.iroh.stream.AdminRpcStreamOutcome
import com.letta.mobile.data.controller.node.iroh.stream.AdminRpcStreamedCall
import com.letta.mobile.data.controller.node.iroh.stream.AdminRpcStreamedHandler
import com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Refusal
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.ActiveVoiceDevices
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.DeviceStand
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceConversations
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceReply
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceTurns
import com.letta.mobile.data.controller.node.iroh.voice.voiceWire
import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.voice.host.v2.HostVoiceV2Settings
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import com.letta.mobile.data.voice.host.v2.base.VoiceTurnId
import com.letta.mobile.data.voice.host.v2.turn.TurnCancelRequest
import com.letta.mobile.data.voice.host.v2.turn.TurnInputKind
import com.letta.mobile.data.voice.host.v2.turn.TurnOutcome
import com.letta.mobile.data.voice.host.v2.turn.TurnRejoinRequest
import com.letta.mobile.data.voice.host.v2.turn.TurnStartRequest
import com.letta.mobile.data.voice.host.v2.turn.TurnSummary
import com.letta.mobile.data.voice.host.v2.turn.TurnTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun AdminRpcRequestContext?.voicePeer(capability: String = IrohPeerCapabilities.CHAT_SEND): String =
    this?.takeIf { it.authenticated && it.pairedDevice && capability in it.grantedCapabilities }
        ?.authenticatedEndpointId ?: adminError("forbidden")

internal fun <T> voiceParams(serializer: KSerializer<T>, params: JsonObject?): T = try {
    LettaJson.wire.decodeFromJsonElement(serializer, params ?: JsonObject(emptyMap()))
} catch (_: IllegalArgumentException) {
    adminError("voice.invalid_request")
}

internal fun voiceTarget(settings: HostVoiceV2Settings, target: TurnTarget, authorizedAgentIds: Set<String>?) =
    (target.agentId ?: if (target.wakeModelId == null) settings.primaryAgentId else
        settings.wakeAssignments.firstOrNull { it.modelId == target.wakeModelId }?.agentId)
        ?.also { if (authorizedAgentIds?.let { agents -> it.value !in agents } == true) adminError("forbidden") }
        ?: adminError("voice.v2.unknown_phrase")

internal class VoiceTurnCoordinator(
    private val devices: ActiveVoiceDevices,
    private val scope: CoroutineScope,
    private val conversations: VoiceConversations,
    private val turns: VoiceTurns,
    private val settings: suspend () -> HostVoiceV2Settings,
    private val arbiter: java.util.concurrent.atomic.AtomicBoolean,
) {
    private val records = mutableMapOf<Pair<String, VoiceTurnId>, Turn>()

    init {
        devices.onStopped { peer, _ ->
            synchronized(records) { records.filterKeys { it.first == peer }.values.forEach { it.job.cancel() } }
        }
    }

    private class Turn(val request: TurnStartRequest) {
        val frames = MutableStateFlow<List<JsonObject>>(emptyList())
        val result = CompletableDeferred<AdminRpcStreamOutcome>()
        lateinit var job: Job
        var offset = 0
        fun add(frame: JsonObject) = synchronized(this) {
            val next = frames.value + frame
            if (next.size > 256) offset++
            frames.value = next.takeLast(256)
        }
    }

    fun register(router: AdminRpcRouter) {
        stream(router, HostVoiceV2Wire.TURN_START, ::start)
        stream(router, HostVoiceV2Wire.TURN_REJOIN, ::rejoin)
        router.registerScoped(HostVoiceV2Wire.TURN_CANCEL) { params, context ->
            val peer = context.voicePeer()
            val request = voiceParams(TurnCancelRequest.serializer(), params)
            synchronized(records) { records[peer to request.turnId] }?.job?.cancel()
                ?: adminError("voice.v2.unknown_turn")
            buildJsonObject { put("turn_id", request.turnId.value) }
        }
    }

    private fun stream(router: AdminRpcRouter, name: String, run: suspend (AdminRpcStreamedCall) -> AdminRpcStreamOutcome) {
        router.registerStreamed(object : AdminRpcStreamedHandler {
            override val method = name
            override val cancelledError = "voice.cancelled"
            override suspend fun serve(call: AdminRpcStreamedCall) = try {
                run(call)
            } catch (failure: AdminRpcClientError) {
                AdminRpcStreamOutcome.Failure(failure.message ?: "voice.invalid_request")
            }
        }) { _, context -> context.voicePeer(); adminError("voice.invalid_request") }
    }

    private suspend fun start(call: AdminRpcStreamedCall): AdminRpcStreamOutcome {
        val peer = call.authenticatedEndpointId?.takeIf { call.pairedDevice && IrohPeerCapabilities.CHAT_SEND in call.grantedCapabilities }
            ?: adminError("forbidden")
        val request = voiceParams(TurnStartRequest.serializer(), call.params)
        val text = request.input.text?.takeIf { it.isNotBlank() && request.input.kind == TurnInputKind.TEXT }
            ?: adminError("voice.invalid_request")
        val epoch = (devices.stand(peer) as? DeviceStand.Active)?.epoch
            ?: adminError("voice.v2.standby")
        val agent = voiceTarget(settings(), request.target, call.authorizedAgentIds)
        val key = peer to request.turnId
        val (turn, duplicate) = synchronized(records) {
            records[key]?.let { return@synchronized it to true }
            if (!arbiter.compareAndSet(false, true)) return AdminRpcStreamOutcome.Failure("voice.busy")
            val record = Turn(request)
            records[key] = record
            record.job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val conversation = conversations.conversationFor(
                        agent, request.target.focus?.takeIf { it.agentId == agent }?.conversationId,
                    )
                    record.add(buildJsonObject {
                        put("event", "accepted"); put("turn_id", request.turnId.value)
                        put("agent_id", agent.value); put("conversation_id", conversation.value); put("duplicate", false)
                    })
                    record.add(buildJsonObject { put("event", "decision"); put("route", "answer") })
                    var segment = 0
                    var outcome = TurnOutcome.AGENT_UNAVAILABLE
                    withTimeoutOrNull(60_000) {
                        turns.submit(agent, conversation, request.turnId, text).collect { reply ->
                            if (!devices.isActive(peer, epoch)) throw CancellationException()
                            when (reply) {
                                is VoiceReply.Text -> record.add(buildJsonObject {
                                    put("event", "reply_text"); put("role", "answer"); put("segment", segment++); put("text", reply.text)
                                })
                                is VoiceReply.Finished -> if (!reply.failed) outcome = TurnOutcome.ANSWERED
                            }
                        }
                    }
                    record.result.complete(AdminRpcStreamOutcome.Success(voiceWire(
                        TurnSummary.serializer(), TurnSummary(request.turnId, conversation, agent, outcome),
                    )))
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: VoiceV2Refusal) {
                    record.result.complete(AdminRpcStreamOutcome.Failure(failure.wire))
                } catch (_: Exception) {
                    record.result.complete(AdminRpcStreamOutcome.Failure("voice.upstream_bad_response"))
                }
            }
            record.job.invokeOnCompletion { failure ->
                arbiter.set(false)
                val error = if (failure is CancellationException) "voice.cancelled" else "voice.upstream_bad_response"
                record.result.complete(AdminRpcStreamOutcome.Failure(error))
                scope.launch { delay(300_000); synchronized(records) { records.remove(key, record) } }
            }
            record.job.start()
            record to false
        }
        if (turn.request != request) return AdminRpcStreamOutcome.Failure("voice.invalid_request")
        return replay(turn, call, 0, duplicate)
    }

    private suspend fun rejoin(call: AdminRpcStreamedCall): AdminRpcStreamOutcome {
        val peer = call.authenticatedEndpointId?.takeIf { call.pairedDevice && IrohPeerCapabilities.CHAT_SEND in call.grantedCapabilities }
            ?: return AdminRpcStreamOutcome.Failure("forbidden")
        val request = voiceParams(TurnRejoinRequest.serializer(), call.params)
        val turn = synchronized(records) { records[peer to request.turnId] }
            ?: return AdminRpcStreamOutcome.Failure("voice.v2.unknown_turn")
        return replay(turn, call, request.afterSeq.coerceAtLeast(-1).toLong() + 1, false)
    }

    private suspend fun replay(
        turn: Turn, call: AdminRpcStreamedCall, start: Long, duplicate: Boolean,
    ): AdminRpcStreamOutcome = coroutineScope {
        var index = start
        val done = launch { turn.result.await(); turn.frames.value = turn.frames.value + JsonObject(emptyMap()) }
        try {
            while (true) {
                turn.frames.first { synchronized(turn) { turn.offset + it.size > index } || turn.result.isCompleted }
                val next = synchronized(turn) {
                    index = maxOf(index, turn.offset.toLong())
                    turn.frames.value.getOrNull((index - turn.offset).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                }
                if (next.isNullOrEmpty()) break
                call.emit(if (duplicate && index == 0L) JsonObject(next + ("duplicate" to JsonPrimitive(true))) else next)
                index++
            }
            turn.result.await()
        } finally {
            done.cancel()
        }
    }
}
