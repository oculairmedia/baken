package com.letta.mobile.data.controller.node.iroh.voice.v2.host

import com.letta.mobile.data.controller.node.iroh.AdminRpcRequestContext
import com.letta.mobile.data.controller.node.iroh.AdminRpcRouter
import com.letta.mobile.data.controller.node.iroh.AdminRpcRoutes
import com.letta.mobile.data.controller.node.iroh.adminError
import com.letta.mobile.data.controller.node.iroh.hostWireJson
import com.letta.mobile.data.controller.node.iroh.stream.AdminRpcStreamOutcome
import com.letta.mobile.data.controller.node.iroh.stream.AdminRpcStreamedCall
import com.letta.mobile.data.controller.node.iroh.stream.AdminRpcStreamedHandler
import com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Failure
import com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Refusal
import com.letta.mobile.data.controller.node.iroh.voice.v2.core.voiceV2Invalid
import com.letta.mobile.data.controller.node.iroh.voice.v2.core.voiceV2Refuse
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.ActiveVoiceDevices
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.DeviceStand
import com.letta.mobile.data.controller.node.iroh.voice.v2.settings.VoiceSettingsStore
import com.letta.mobile.data.controller.node.iroh.voice.v2.settings.WakeCatalogSource
import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.voice.host.HostVoiceErrorCode
import com.letta.mobile.data.voice.host.v2.DeviceSelectRequest
import com.letta.mobile.data.voice.host.v2.DeviceStanding
import com.letta.mobile.data.voice.host.v2.DeviceState
import com.letta.mobile.data.voice.host.v2.HostVoiceV2Settings
import com.letta.mobile.data.voice.host.v2.HostVoiceV2SettingsWrite
import com.letta.mobile.data.voice.host.v2.PairedPeerId
import com.letta.mobile.data.voice.host.v2.VoiceLiveSettings
import com.letta.mobile.data.voice.host.v2.WakeAssetRequest
import com.letta.mobile.data.voice.host.v2.WakeAssetSummary
import com.letta.mobile.data.voice.host.v2.WakeCatalog
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import com.letta.mobile.data.voice.host.v2.base.WakeCatalogRevision
import com.letta.mobile.data.voice.host.v2.live.CallStateKind
import com.letta.mobile.data.voice.host.v2.live.LiveStateResult
import com.letta.mobile.data.voice.host.v2.turn.TurnCancelRequest
import com.letta.mobile.data.voice.host.v2.turn.TurnStartRequest
import com.letta.mobile.util.Telemetry
import com.letta.mobile.util.attr
import java.security.MessageDigest
import kotlin.io.encoding.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The voice endpoint v2 routes (`docs/reference/contracts/voice-endpoint-v2.md`) a host serves for hands-free voice: the
 * host-owned settings (primary agent, per-agent wake phrases), the wake catalog and its model bytes, the active device,
 * and the streamed hands-free turn. Registers the methods below and advertises `voice_endpoint_v2`.
 *
 * Live calls (`voice.v2.live.*` and the call ALPN) are not served by this pass: `live.state` answers "no call",
 * `live.start` and `live.end` answer `voice.unsupported`, and `settings.get` says `live.available: false`, so a client
 * never offers a call. `turn.rejoin` answers `voice.v2.unknown_turn` (no replay buffer yet): a client re-sends the turn.
 *
 * A [VoiceV2Refusal] answers exactly its code; any other failure is the router's fixed internal error. Telemetry carries
 * the method, the outcome code and the duration only: never words, audio, an address or a key.
 */
internal class VoiceV2Routes(
    private val settings: VoiceSettingsStore,
    private val catalog: WakeCatalogSource,
    private val devices: ActiveVoiceDevices,
    private val turns: VoiceTurnService,
) : AdminRpcRoutes {
    override fun register(router: AdminRpcRouter) {
        router.voice(HostVoiceV2Wire.SETTINGS_GET) { _, _ -> wire(HostVoiceV2Settings.serializer(), settingsStatus()) }
        router.voice(HostVoiceV2Wire.SETTINGS_SET) { params, _ ->
            val write = decode(HostVoiceV2SettingsWrite.serializer(), params)
            if (write.contractVersion != HostVoiceV2Wire.CONTRACT_VERSION) voiceV2Invalid()
            settings.write(write)
            wire(HostVoiceV2Settings.serializer(), settingsStatus())
        }
        router.voice(HostVoiceV2Wire.WAKE_CATALOG) { _, _ -> wire(WakeCatalog.serializer(), wakeCatalog()) }
        router.voice(HostVoiceV2Wire.DEVICE_STATE) { _, context -> wire(DeviceState.serializer(), standing(peerOf(context))) }
        router.voice(HostVoiceV2Wire.DEVICE_SELECT) { params, context ->
            val peer = peerOf(context)
            val request = decode(DeviceSelectRequest.serializer(), params ?: JsonObject(emptyMap()))
            if (!request.takeover && devices.stand(peer) == DeviceStand.Standby) voiceV2Refuse(VoiceV2Failure.STANDBY)
            devices.select(peer)
            wire(DeviceState.serializer(), standing(peer))
        }
        router.voice(HostVoiceV2Wire.DEVICE_RELEASE) { _, context ->
            val peer = peerOf(context)
            devices.release(peer)
            wire(DeviceState.serializer(), standing(peer))
        }
        router.voice(HostVoiceV2Wire.TURN_CANCEL) { params, context ->
            val request = decode(TurnCancelRequest.serializer(), params)
            turns.cancel(peerOf(context), request.turnId)
            buildJsonObject { put("turn_id", request.turnId.value) }
        }
        router.voice(HostVoiceV2Wire.LIVE_STATE) { _, _ -> wire(LiveStateResult.serializer(), LiveStateResult(state = CallStateKind.NONE)) }
        router.voice(HostVoiceV2Wire.LIVE_START) { _, _ -> voiceV2Refuse(VoiceV2Failure.UNSUPPORTED) }
        router.voice(HostVoiceV2Wire.LIVE_END) { _, _ -> voiceV2Refuse(VoiceV2Failure.UNSUPPORTED) }
        router.streamed(wakeAsset)
        router.streamed(turnStart)
        router.streamed(turnRejoin)
        router.featureCapabilities += HostVoiceV2Wire.CAPABILITY
    }

    /** The stored settings with the facts this host serves: text triage, no live calls. */
    private suspend fun settingsStatus(): HostVoiceV2Settings = settings.status().copy(
        catalogRevision = catalogRevision(),
        live = VoiceLiveSettings(available = false),
    )

    private fun wakeCatalog(): WakeCatalog = WakeCatalog(revision = catalogRevision(), entries = catalog.entries())

    /** The catalog's revision: a digest of what it lists, so it changes exactly when the catalog does. */
    private fun catalogRevision(): WakeCatalogRevision {
        val digest = MessageDigest.getInstance("SHA-256")
        catalog.entries().forEach { digest.update("${it.modelId.value}:${it.sha256}:${it.sizeBytes}:${it.devOnly};".toByteArray()) }
        return WakeCatalogRevision("c-" + digest.digest().take(REVISION_BYTES).joinToString("") { "%02x".format(it) })
    }

    private suspend fun standing(peer: PairedPeerId): DeviceState = DeviceState(
        state = when (devices.stand(peer)) {
            is DeviceStand.Active -> DeviceStanding.ACTIVE
            DeviceStand.Standby -> DeviceStanding.STANDBY
            DeviceStand.NoneActive -> DeviceStanding.NONE
        },
        settingsRevision = settings.status().revision,
    )

    /** `voice.v2.wake.asset`: the catalogued model's bytes, from `from_offset`, in frames of at most 64 KiB. */
    private val wakeAsset = object : AdminRpcStreamedHandler {
        override val method: String = HostVoiceV2Wire.WAKE_ASSET
        override val cancelledError: String = HostVoiceErrorCode.CANCELLED.wire

        override suspend fun serve(call: AdminRpcStreamedCall): AdminRpcStreamOutcome = answered(method) {
            val request = decode(WakeAssetRequest.serializer(), call.params)
            val entry = catalog.entries().firstOrNull { it.modelId == request.modelId } ?: voiceV2Refuse(VoiceV2Failure.UNKNOWN_MODEL)
            var offset = request.fromOffset ?: 0L
            if (offset < 0 || offset > entry.sizeBytes) voiceV2Invalid()
            while (offset < entry.sizeBytes) {
                val slice = catalog.slice(request.modelId, offset) ?: voiceV2Refuse(VoiceV2Failure.UNKNOWN_MODEL)
                if (slice.bytes.isEmpty()) voiceV2Refuse(VoiceV2Failure.INTERNAL)
                call.emit(
                    buildJsonObject {
                        put("event", ASSET_EVENT)
                        put("offset", offset)
                        put("bytes", Base64.encode(slice.bytes))
                    },
                )
                offset += slice.bytes.size
                if (slice.last) break
            }
            wire(WakeAssetSummary.serializer(), WakeAssetSummary(entry.modelId, entry.sizeBytes, entry.sha256))
        }
    }

    /** `voice.v2.turn.start`: one hands-free turn, streamed. */
    private val turnStart = object : AdminRpcStreamedHandler {
        override val method: String = HostVoiceV2Wire.TURN_START
        override val cancelledError: String = HostVoiceErrorCode.CANCELLED.wire

        override suspend fun serve(call: AdminRpcStreamedCall): AdminRpcStreamOutcome = answered(method) {
            val request = decode(TurnStartRequest.serializer(), call.params)
            turns.run(peerOf(call.context), request, call::emit)
        }
    }

    /** `voice.v2.turn.rejoin`: this host keeps no replay buffer yet, so every turn is unknown to a rejoin. */
    private val turnRejoin = object : AdminRpcStreamedHandler {
        override val method: String = HostVoiceV2Wire.TURN_REJOIN
        override val cancelledError: String = HostVoiceErrorCode.CANCELLED.wire

        override suspend fun serve(call: AdminRpcStreamedCall): AdminRpcStreamOutcome = answered(method) {
            voiceV2Refuse(VoiceV2Failure.UNKNOWN_TURN)
        }
    }

    private suspend fun answered(method: String, work: suspend () -> JsonElement): AdminRpcStreamOutcome {
        val started = System.nanoTime()
        return try {
            AdminRpcStreamOutcome.Success(work()).also { VoiceV2Telemetry.answered(method, SUCCESS, started) }
        } catch (refusal: VoiceV2Refusal) {
            VoiceV2Telemetry.answered(method, refusal.code.wire, started)
            AdminRpcStreamOutcome.Failure(refusal.code.wire)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (expectedFailure: Exception) {
            VoiceV2Telemetry.answered(method, INTERNAL, started)
            throw expectedFailure
        }
    }

    private fun AdminRpcRouter.streamed(handler: AdminRpcStreamedHandler) =
        registerStreamed(handler) { _, _ ->
            // Valid only on a request stream of its own; on the control channel it is a malformed request.
            VoiceV2Telemetry.answered(handler.method, VoiceV2Failure.INVALID_REQUEST.wire, 0L)
            adminError(VoiceV2Failure.INVALID_REQUEST.wire)
        }

    private fun AdminRpcRouter.voice(
        method: String,
        handler: suspend (JsonObject?, AdminRpcRequestContext) -> JsonElement,
    ) = registerScoped(method) { params, context ->
        val started = System.nanoTime()
        try {
            handler(params, context).also { VoiceV2Telemetry.answered(method, SUCCESS, started) }
        } catch (refusal: VoiceV2Refusal) {
            VoiceV2Telemetry.answered(method, refusal.code.wire, started)
            adminError(refusal.code.wire)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (expectedFailure: Exception) {
            VoiceV2Telemetry.answered(method, INTERNAL, started)
            throw expectedFailure
        }
    }

    internal companion object {
        private const val SUCCESS = "success"
        private const val INTERNAL = "internal"
        private const val ASSET_EVENT = "asset"
        private const val REVISION_BYTES = 6

        /**
         * The paired peer a request came from: the endpoint id its connection authenticated. A request with none (the
         * in-process shell, a direct dispatch) is the host's own local device.
         */
        fun peerOf(context: AdminRpcRequestContext?): PairedPeerId = PairedPeerId(context?.authenticatedEndpointId ?: LOCAL_PEER)

        /** The peer id of requests that carry no authenticated endpoint. */
        const val LOCAL_PEER: String = "local"

        fun <T> decode(serializer: KSerializer<T>, params: JsonObject?): T =
            runCatching { LettaJson.wire.decodeFromJsonElement(serializer, params ?: voiceV2Invalid()) }.getOrElse { voiceV2Invalid() }

        fun <T> wire(serializer: KSerializer<T>, value: T): JsonElement = hostWireJson(serializer, value)
    }
}

/** The only v2 route telemetry: which method, how it ended, how long it took. */
internal object VoiceV2Telemetry {
    private const val TAG = "VoiceHostV2"
    private const val NANOS_PER_MILLI = 1_000_000L

    fun answered(method: String, outcome: String, startedNanos: Long) {
        val durationMs = if (startedNanos == 0L) 0L else (System.nanoTime() - startedNanos) / NANOS_PER_MILLI
        Telemetry.event(TAG, "request.answered", "method" attr method, "outcome" attr outcome, "durationMs" attr durationMs)
    }

    fun event(name: String, vararg fields: Pair<String, Any?>) {
        Telemetry.event(TAG, name, *fields.map { (key, value) -> key attr value?.toString() }.toTypedArray())
    }
}
