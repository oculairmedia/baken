package com.letta.mobile.data.voice.pipeline.wake

import com.letta.mobile.data.voice.WakeModelId
import com.letta.mobile.data.voice.WakePhrase
import com.letta.mobile.data.voice.WakeSensitivity
import com.letta.mobile.data.voice.audio.AudioFrameFormat
import com.letta.mobile.data.voice.host.client.HostVoiceLink
import com.letta.mobile.data.voice.session.choice.WakeWordEnvironment
import com.letta.mobile.data.voice.session.choice.WakeWordKit
import com.letta.mobile.data.voice.session.choice.WakeWordProvider
import com.letta.mobile.data.voice.wake.WakeWordBinding
import com.letta.mobile.data.voice.wake.WakeWordEngines
import com.letta.mobile.data.voice.wake.openwakeword.OpenWakeWordEngine
import com.letta.mobile.data.voice.wake.openwakeword.OpenWakeWordPhrase
import com.letta.mobile.data.voice.wake.openwakeword.OpenWakeWordSharedModels
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/**
 * The wake phrases the host assigned, as a [WakeWordKit] over openWakeWord: [prepare] reads the host's
 * settings (`voice.v2.settings.get`: the models assigned to agents) and catalog (`voice.v2.wake.catalog`),
 * keeps the assigned models the host's catalog lists (dev-only ones only where [WakeWordEnvironment.allowDevOnly]),
 * and arms them at the per-device sensitivity (the catalog's value is only the starting point). The models
 * are provisioned from the host ([HostWakeAssets]) when the engine opens, after the person's opt-in, and
 * the shared front end is pinned in the app. A host without assignments, a catalog nobody can use, or any
 * failure leaves no kit: voice carries on with a tap.
 */
class HostWakeWords(
    private val link: HostVoiceLink,
    private val environment: WakeWordEnvironment,
    private val enabled: () -> Boolean,
    private val sensitivity: () -> WakeSensitivity? = { null },
) : WakeWordProvider {
    override suspend fun prepare(): WakeWordKit? {
        if (!enabled() || HOST_CAPABILITY !in link.hostCapabilities) return null
        val models = models() ?: return null
        if (models.isEmpty()) return null
        val allowed = { models.map { it.asset } + listOf(OpenWakeWordSharedModels.mel, OpenWakeWordSharedModels.embedding) }
        val assets = HostWakeAssets(link, environment.fileSystem, environment.directory, enabled, allowed)
        val engine = OpenWakeWordEngine(models, environment.inference)
        val engines = WakeWordEngines().apply { register(WakeWordBinding(engine, assets)) }
        return WakeWordKit(
            engines, engine.descriptor.format.let { AudioFrameFormat(it.sampleRateHz, it.channels, it.frameSamples) },
            phrases(models), engine.descriptor.id,
        )
    }

    /** The assigned models the host's catalog lists, or null when the host could not say. */
    private suspend fun models(): List<OpenWakeWordPhrase>? = try {
        usable(assigned(), catalog())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    /** Each model's phrase, at this device's sensitivity when the person chose one. */
    private fun phrases(models: List<OpenWakeWordPhrase>): List<WakePhrase> {
        val chosen = sensitivity()
        return models.map { model -> model.wakePhrase().let { if (chosen == null) it else it.copy(sensitivity = chosen) } }
    }

    private suspend fun assigned(): List<String> {
        val result = result("voice.v2.settings.get") ?: return emptyList()
        val list = result["wake_assignments"] as? JsonArray ?: return emptyList()
        return list.mapNotNull { (it as? JsonObject)?.text("model_id") }.distinct().take(OpenWakeWordEngine.MAX_PHRASES)
    }

    private suspend fun catalog(): List<JsonObject> =
        (result("voice.v2.wake.catalog")?.get("entries") as? JsonArray)?.jsonArray?.map { it.jsonObject }.orEmpty()

    private fun usable(assigned: List<String>, entries: List<JsonObject>): List<OpenWakeWordPhrase> {
        val byId = entries.associateBy { it.text("model_id") }
        return assigned.mapNotNull { id -> byId[id]?.let { entry -> phrase(id, entry) } }
    }

    /** The catalog [entry] for [id] as a phrase, unless it is dev-only where that is not allowed or it is incomplete. */
    private fun phrase(id: String, entry: JsonObject): OpenWakeWordPhrase? {
        val devOnly = (entry["dev_only"] as? JsonPrimitive)?.booleanOrNull == true
        val allowed = !devOnly || environment.allowDevOnly
        return if (allowed) runCatching { catalogPhrase(id, entry, devOnly) }.getOrNull() else null
    }

    /** The phrase the catalog [entry] describes, or null when its label, digest or size is missing. */
    private fun catalogPhrase(id: String, entry: JsonObject, devOnly: Boolean): OpenWakeWordPhrase? {
        val label = entry.text("label") ?: return null
        val sha256 = entry.text("sha256") ?: return null
        val sizeBytes = (entry["size_bytes"] as? JsonPrimitive)?.longOrNull ?: return null
        return OpenWakeWordPhrase(
            modelId = WakeModelId(id),
            label = label,
            file = "$id.onnx",
            sha256 = sha256,
            sizeBytes = sizeBytes,
            defaultSensitivity = (entry["default_sensitivity"] as? JsonPrimitive)?.floatOrNull ?: WakeSensitivity.Default.value,
            licence = entry.text("licence") ?: "host catalog",
            devOnly = devOnly,
        )
    }

    private suspend fun result(method: String): JsonObject? {
        val reply = link.call(method, JsonObject(emptyMap()))
        return if (reply.success) reply.result as? JsonObject else null
    }

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private companion object {
        const val HOST_CAPABILITY = "voice_endpoint_v2"
    }
}
