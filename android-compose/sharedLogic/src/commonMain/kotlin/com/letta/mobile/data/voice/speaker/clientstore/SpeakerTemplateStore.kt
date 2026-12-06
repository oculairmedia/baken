package com.letta.mobile.data.voice.speaker.clientstore

import com.letta.mobile.data.storage.SecureSettingsStore
import com.letta.mobile.data.voice.speaker.SpeakerEmbedding
import com.letta.mobile.data.voice.speaker.SpeakerModels
import com.letta.mobile.data.voice.speaker.SpeakerTemplate
import com.letta.mobile.data.voice.speaker.SpeakerTemplates
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.io.encoding.Base64

/**
 * The enrolled voice, kept on this device only (the `voice.speaker.template` device fact of the client store): one
 * versioned line `v1;<model id>;<base64 little-endian floats>` in the platform's encrypted settings
 * store (Android: EncryptedSharedPreferences under a Keystore master key, so a restored backup cannot
 * decrypt it and the app excludes the file from backup; desktop: the encrypting store with this key
 * registered as sensitive). No audio is ever stored. A template of another model or version is
 * treated as absent and removed, so a model change asks the person to enroll again.
 */
class SpeakerTemplateStore(private val settings: SecureSettingsStore) : SpeakerTemplates {
    private val state = MutableStateFlow(read())

    /** The enrolled voice, or null when none is (barge-in then works as without enrollment). */
    override val template: StateFlow<SpeakerTemplate?> = state.asStateFlow()

    /** Stores [template], replacing any earlier one. */
    override fun save(template: SpeakerTemplate) {
        val values = template.embedding.values
        val bytes = ByteArray(values.size * Float.SIZE_BYTES)
        values.forEachIndexed { index, value ->
            val bits = value.toRawBits()
            for (shift in 0 until Float.SIZE_BYTES) bytes[index * Float.SIZE_BYTES + shift] = (bits ushr (shift * Byte.SIZE_BITS)).toByte()
        }
        settings.putDurableString(KEY, listOf(VERSION, template.modelId, Base64.encode(bytes)).joinToString(SEPARATOR))
        bytes.fill(0)
        state.value = template
    }

    /** Deletes the enrolled voice. */
    override fun clear() {
        settings.remove(KEY)
        state.value = null
    }

    private fun read(): SpeakerTemplate? {
        val stored = settings.getString(KEY) ?: return null
        val parsed = parse(stored)
        if (parsed == null) settings.remove(KEY)
        return parsed
    }

    private fun parse(stored: String): SpeakerTemplate? {
        val parts = stored.split(SEPARATOR)
        if (parts.size != 3 || parts[0] != VERSION || parts[1] != SpeakerModels.MODEL_ID) return null
        val bytes = runCatching { Base64.decode(parts[2]) }.getOrNull() ?: return null
        if (bytes.size != DIMENSIONS * Float.SIZE_BYTES) return null
        val values = FloatArray(DIMENSIONS) { index ->
            var bits = 0
            for (shift in 0 until Float.SIZE_BYTES) {
                bits = bits or ((bytes[index * Float.SIZE_BYTES + shift].toInt() and BYTE_MASK) shl (shift * Byte.SIZE_BITS))
            }
            Float.fromBits(bits)
        }
        bytes.fill(0)
        return SpeakerEmbedding.normalized(values)?.let { SpeakerTemplate(parts[1], it) }
    }

    /** Storage. */
    companion object {
        /** The settings key; register it as sensitive wherever a store encrypts per key. */
        const val KEY: String = "voice.speaker.template"
        private const val VERSION = "v1"
        private const val SEPARATOR = ";"
        private const val DIMENSIONS = 512
        private const val BYTE_MASK = 0xff
    }
}
