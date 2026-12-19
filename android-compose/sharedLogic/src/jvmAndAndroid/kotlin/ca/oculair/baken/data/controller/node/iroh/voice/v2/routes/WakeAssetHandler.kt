package ca.oculair.baken.data.controller.node.iroh.voice.v2.routes

import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.controller.node.iroh.stream.AdminRpcStreamOutcome
import ca.oculair.baken.data.controller.node.iroh.stream.AdminRpcStreamedCall
import ca.oculair.baken.data.controller.node.iroh.stream.AdminRpcStreamedHandler
import ca.oculair.baken.data.controller.node.iroh.voice.v2.settings.WakeCatalogSource
import ca.oculair.baken.data.controller.node.iroh.voice.voiceWire
import ca.oculair.baken.data.controller.node.iroh.voice.v2.core.voicePeerOrNull
import ca.oculair.baken.data.serialization.LettaJson
import ca.oculair.baken.data.voice.host.v2.WakeAssetRequest
import ca.oculair.baken.data.voice.host.v2.WakeAssetSummary
import ca.oculair.baken.data.voice.host.v2.base.HostVoiceV2Wire
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Streams only verified catalog models; the exchange owns frame sequencing and cancellation. */
internal class WakeAssetHandler(private val catalog: WakeCatalogSource) : AdminRpcStreamedHandler {
    override val method = HostVoiceV2Wire.WAKE_ASSET
    override val cancelledError = "voice.cancelled"

    override suspend fun serve(call: AdminRpcStreamedCall): AdminRpcStreamOutcome = withContext(Dispatchers.IO) {
        if (call.voicePeerOrNull(IrohPeerCapabilities.CHAT_READ) == null) {
            return@withContext failure("forbidden")
        }
        val params = call.params ?: return@withContext failure("voice.invalid_request")
        val request = try {
            LettaJson.wire.decodeFromJsonElement(WakeAssetRequest.serializer(), params)
        } catch (_: SerializationException) {
            return@withContext failure("voice.invalid_request")
        } catch (_: IllegalArgumentException) {
            return@withContext failure("voice.invalid_request")
        }
        val entry = catalog.entries().firstOrNull { it.modelId == request.modelId }
            ?: return@withContext failure("voice.v2.unknown_model")
        var offset = request.fromOffset ?: 0L
        if (offset !in 0..entry.sizeBytes) return@withContext failure("voice.invalid_request")
        while (offset < entry.sizeBytes) {
            val limit = minOf(HostVoiceV2Wire.MAX_ASSET_FRAME_BYTES.toLong(), entry.sizeBytes - offset).toInt()
            val slice = catalog.slice(request.modelId, offset, limit)
                ?: return@withContext failure("voice.v2.unknown_model")
            if (slice.bytes.isEmpty()) return@withContext failure("voice.v2.unknown_model")
            call.emit(buildJsonObject {
                put("event", "asset")
                put("offset", offset)
                put("bytes", Base64.getEncoder().encodeToString(slice.bytes))
            })
            offset += slice.bytes.size
        }
        val result = WakeAssetSummary(entry.modelId, entry.sizeBytes, entry.sha256)
        AdminRpcStreamOutcome.Success(voiceWire(WakeAssetSummary.serializer(), result))
    }

    private fun failure(code: String) = AdminRpcStreamOutcome.Failure(code)
}
