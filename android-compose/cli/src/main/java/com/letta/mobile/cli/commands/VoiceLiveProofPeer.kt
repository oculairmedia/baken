package com.letta.mobile.cli.commands

import com.letta.mobile.data.controller.node.iroh.FileIrohSecretKeyStore
import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.transport.ChannelTransportState
import com.letta.mobile.data.transport.appserver.AppServerInboundFrame
import com.letta.mobile.data.transport.iroh.IrohChannelTransport
import com.letta.mobile.data.voice.host.client.LiveVoiceStream
import com.letta.mobile.data.voice.host.v2.DeviceSelectRequest
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2ErrorCode
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import com.letta.mobile.data.voice.host.v2.base.VoiceAgentId
import com.letta.mobile.data.voice.host.v2.base.VoiceCallId
import com.letta.mobile.data.voice.host.v2.live.CallStateKind
import com.letta.mobile.data.voice.host.v2.live.LiveAudioFormat
import com.letta.mobile.data.voice.host.v2.live.LiveEndRequest
import com.letta.mobile.data.voice.host.v2.live.LiveStartRequest
import com.letta.mobile.data.voice.host.v2.live.LiveStartResult
import com.letta.mobile.data.voice.host.v2.live.LiveStateResult
import com.letta.mobile.data.voice.host.v2.turn.TurnTarget
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlin.time.Duration.Companion.milliseconds

/** A wrapper process under test: [label] names it in results, [url] is how a client dials it. */
internal class BuildUnderTest(val label: String, val url: String, val directory: java.io.File) {
    /** The wrapper's own stdout/stderr, where its telemetry (`live.context.sent`) is printed. */
    val log: java.io.File get() = directory.resolve("wrapper.log")

    override fun toString(): String = "BuildUnderTest($label)"
}

/** A call the host started: its id and the open live stream. */
internal class StartedCall(val id: VoiceCallId, val stream: LiveVoiceStream)

/** Why a call could not be started, as the host's own code or a local reason. */
internal class StartFailure(val reason: String) : Exception(reason)

/**
 * One client of one wrapper, speaking what the app speaks: a paired device's Iroh connection (the app's own
 * [IrohChannelTransport]), `voice.v2.device.select` and `voice.v2.live.start` as `HostLiveVoiceSession` sends them, then the
 * live stream. The paired identity is the key in [keyFile], which the wrapper's temporary pairing store knows.
 */
internal class ProofPeer(private val build: BuildUnderTest, keyFile: java.io.File) {
    private val transport = IrohChannelTransport(forcedIrohUrl = build.url, secretKeyStore = FileIrohSecretKeyStore(keyFile.path))

    /**
     * Dials the wrapper. [token] is blank for a paired device (it is known by its NodeId), `invite:<secret>` for the one
     * dial that redeems an invite, or the bootstrap bearer for the admin session that sets the proof up.
     */
    suspend fun connect(token: String = "", timeoutMs: Long = CONNECT_TIMEOUT_MS) {
        transport.connect(build.url, token, "voice-proof", "voice-live-proof-1")
        val connected = withTimeoutOrNull(timeoutMs.milliseconds) {
            while (transport.state.value !is ChannelTransportState.Connected) delay(POLL_MS.milliseconds)
            true
        }
        if (connected != true) throw StartFailure("connect_timeout")
    }

    /** Whether the host advertises the voice v2 endpoint on this connection. */
    fun hasVoiceV2(): Boolean = HostVoiceV2Wire.CAPABILITY in transport.hostCapabilities

    /** One `admin_rpc`. */
    suspend fun call(method: String, params: JsonObject): AppServerInboundFrame.AdminRpcResponse =
        transport.adminRpc(method = method, path = "", body = params.toString())

    /** `voice.v2.device.select` with a takeover, as an explicit start sends it; whether the host accepted this device. */
    suspend fun selectDevice(): Boolean {
        val params = LettaJson.wire.encodeToJsonElement(DeviceSelectRequest(takeover = true)).jsonObject
        return call(HostVoiceV2Wire.DEVICE_SELECT, params).success
    }

    /**
     * `live.start` as the app sends it: a standby device selects itself with a takeover and starts again. The host's refusal
     * code becomes the [StartFailure] reason; an unsupported live transport is refused as the app refuses it.
     */
    suspend fun start(agent: String): StartedCall {
        val request = LiveStartRequest(target = TurnTarget(agentId = VoiceAgentId(agent)))
        val params = LettaJson.wire.encodeToJsonElement(request).jsonObject
        var result = call(HostVoiceV2Wire.LIVE_START, params)
        if (result.error == HostVoiceV2ErrorCode.STANDBY.wire) {
            val select = LettaJson.wire.encodeToJsonElement(DeviceSelectRequest(takeover = true)).jsonObject
            if (!call(HostVoiceV2Wire.DEVICE_SELECT, select).success) throw StartFailure("device_select_refused")
            result = call(HostVoiceV2Wire.LIVE_START, params)
        }
        if (!result.success) throw StartFailure("live_start:${result.error}")
        val started = LettaJson.wire.decodeFromString<LiveStartResult>(checkNotNull(result.result).toString())
        val transportInfo = started.transport
        val supported = transportInfo.alpn == HostVoiceV2Wire.LIVE_ALPN &&
            transportInfo.sampleRateHz == HostVoiceV2Wire.LIVE_SAMPLE_RATE_HZ &&
            transportInfo.channels == 1 && transportInfo.audioFormat == LiveAudioFormat.OPUS
        if (!supported) throw StartFailure("unsupported_live_transport")
        val stream = transport.openLiveVoiceStream(transportInfo.alpn) ?: throw StartFailure("no_live_stream")
        return StartedCall(started.callId, stream)
    }

    /** `live.end`, as `HostLiveVoiceSession.close` sends it after the stream is closed. Whether the host answered success. */
    suspend fun end(id: VoiceCallId): Boolean {
        val params = LettaJson.wire.encodeToJsonElement(LiveEndRequest(id)).jsonObject
        return call(HostVoiceV2Wire.LIVE_END, params).success
    }

    /** Whether the host reports no call for this device. */
    suspend fun stateIsNone(): Boolean {
        val reply = call(HostVoiceV2Wire.LIVE_STATE, JsonObject(emptyMap()))
        val state = reply.result?.let { LettaJson.wire.decodeFromString<LiveStateResult>(it.toString()) }
        return reply.success && state?.state == CallStateKind.NONE
    }

    /** Closes the connection. */
    suspend fun close() {
        runCatching { transport.close() }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 30_000L
        const val POLL_MS = 25L
    }
}
