package com.letta.mobile.data.voice.alba.wire

import kotlinx.serialization.Serializable
import kotlin.jvm.JvmInline
import kotlin.random.Random

/**
 * The id a device announces to the sidecar, six to 64 characters of letters, digits, `_` and `-`
 * (the sidecar maps anything else to one shared anonymous device). It is a random per-install
 * string, not an identity.
 */
@Serializable
@JvmInline
value class AlbaDeviceId(
    /** The id as sent on the wire. */
    val value: String,
) {
    init {
        require(isValid(value)) { "AlbaDeviceId must be 6-64 characters of letters, digits, '_' or '-'" }
    }

    override fun toString(): String = value

    /** Validation and generation. */
    companion object {
        private const val MIN_LENGTH = 6
        private const val MAX_LENGTH = 64
        private const val GENERATED_LENGTH = 12
        private const val ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789"

        /** Whether [candidate] is a device id the sidecar accepts. */
        fun isValid(candidate: String): Boolean =
            candidate.length in MIN_LENGTH..MAX_LENGTH && candidate.all { it.isLetterOrDigit() && it.code < ASCII_LIMIT || it == '_' || it == '-' }

        /** A fresh random id (`d` plus twelve base-36 characters). */
        fun generate(random: Random = Random): AlbaDeviceId =
            AlbaDeviceId("d" + String(CharArray(GENERATED_LENGTH) { ALPHABET[random.nextInt(ALPHABET.length)] }))

        private const val ASCII_LIMIT = 128
    }
}

/**
 * The lease's fencing epoch. It grows by one each time a different device becomes the owner, so a
 * request, stream or socket carrying an older epoch is stale by construction.
 */
@Serializable
@JvmInline
value class LeaseEpoch(
    /** The epoch number. */
    val value: Long,
) {
    override fun toString(): String = value.toString()
}

/** The request id of one utterance; a retried triage reuses it and the server replays its first decision. */
@Serializable
@JvmInline
value class TriageRid(
    /** The id as sent on the wire. */
    val value: String,
) {
    init {
        require(value.isNotBlank()) { "TriageRid cannot be blank" }
    }

    override fun toString(): String = value
}

/** The id of a direct-route job, from a triage decision. */
@Serializable
@JvmInline
value class AlbaJobId(
    /** The id as sent on the wire. */
    val value: String,
) {
    override fun toString(): String = value
}

/** The playback epoch of one duplex call, announced after the handshake; every ack carries it. */
@Serializable
@JvmInline
value class PlaybackEpoch(
    /** The epoch number. */
    val value: Long,
) {
    override fun toString(): String = value.toString()
}

/** The id of one helper request (a lookup or an action) within a call. */
@Serializable
@JvmInline
value class HelperRequestId(
    /** The id number. */
    val value: Int,
) {
    override fun toString(): String = value.toString()
}

/**
 * Words the person said, or a request quoting them, as they appear in a wire message. Its
 * [toString] reports only the length, so the words cannot reach a log or crash report by accident.
 */
@Serializable
@JvmInline
value class AlbaText(
    /** The words; never log or report this value. */
    val value: String,
) {
    override fun toString(): String = "AlbaText(length=${value.length})"
}

/** The base URL of the Alba sidecar, for example `https://voice-host.example:8444`; plain, no query or credentials. */
@JvmInline
value class AlbaSidecarUrl(
    /** The URL. */
    val value: String,
) {
    override fun toString(): String = "AlbaSidecarUrl"
}
