package com.letta.mobile.data.pairing.join

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.jvm.JvmInline

/*
 * letta-mobile-wisqe browser QR login, DESIGN PROTOTYPE: nothing outside this package and its tests
 * refers to these types, and no route, screen or binding reaches them.
 */

/** An Iroh NodeId (Ed25519 public key) as 64 lowercase hex characters. */
@JvmInline
internal value class JoinNodeId private constructor(val hex: String) {
    /** The 32 raw key bytes, the form the comparison code hashes. */
    fun bytes(): ByteArray = ByteArray(BYTES) { index -> hex.substring(index * 2, index * 2 + 2).toInt(HEX_RADIX).toByte() }

    override fun toString(): String = hex

    companion object {
        const val BYTES = 32
        private const val HEX_RADIX = 16
        private val PATTERN = Regex("^[0-9a-f]{64}$")

        /** [raw] as a NodeId; upper case is folded, anything that is not 64 hex characters is null. */
        fun parse(raw: String): JoinNodeId? = raw.lowercase().takeIf(PATTERN::matches)?.let(::JoinNodeId)
    }
}

/**
 * A random 128-bit value encoded as unpadded base64url (22 characters). Generation is a platform
 * port (WebCrypto `getRandomValues` in the browser, `SecureRandom` on a host): `kotlin.random` is not
 * a cryptographic source, so this type only wraps bytes it is given.
 */
@OptIn(ExperimentalEncodingApi::class)
internal object JoinRandom {
    const val BYTES = 16
    private val base64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

    /** [bytes] encoded, or null unless exactly [BYTES] long. */
    fun encode(bytes: ByteArray): String? = bytes.takeIf { it.size == BYTES }?.let(base64::encode)

    /** The bytes of [text], or null unless it is canonical unpadded base64url of [BYTES] bytes. */
    fun decode(text: String): ByteArray? {
        val bytes = runCatching { base64.decode(text) }.getOrNull() ?: return null
        return bytes.takeIf { it.size == BYTES && base64.encode(it) == text }
    }
}

/** The browser's one-time value shown in its QR; a phone must echo it, and it never repeats. */
@JvmInline
internal value class JoinNonce private constructor(val text: String) {
    fun bytes(): ByteArray = checkNotNull(JoinRandom.decode(text))

    /** Never printed in full: it is the secret half of a pending join. */
    override fun toString(): String = "JoinNonce(<redacted>)"

    companion object {
        fun of(bytes: ByteArray): JoinNonce? = JoinRandom.encode(bytes)?.let(::JoinNonce)

        fun parse(text: String): JoinNonce? = JoinRandom.decode(text)?.let { JoinNonce(text) }
    }
}

/**
 * The host's own random contribution, created when a phone asks it to admit a browser and sent only
 * to that browser (over the join connection) and that phone (in the admit result). Because it does not
 * exist when the QR is drawn, nobody can pick a QR whose comparison code collides with another one.
 */
@JvmInline
internal value class HostNonce private constructor(val text: String) {
    fun bytes(): ByteArray = checkNotNull(JoinRandom.decode(text))

    override fun toString(): String = "HostNonce(<redacted>)"

    companion object {
        fun of(bytes: ByteArray): HostNonce? = JoinRandom.encode(bytes)?.let(::HostNonce)

        fun parse(text: String): HostNonce? = JoinRandom.decode(text)?.let { HostNonce(text) }
    }
}
