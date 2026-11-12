package com.letta.mobile.data.pairing.join

import com.letta.mobile.data.canvas.compose.Sha256
import kotlin.jvm.JvmInline

/**
 * The six digits the approving phone and the joining browser both show; the person checks they are
 * the same before approving.
 *
 * Both sides compute it on their own from values each holds first-hand: the host's NodeId (the phone
 * is connected to it; the browser was dialled by it, both proven by the QUIC handshake), the browser's
 * NodeId and nonce (the browser made them; the phone read them from the QR), and the host's nonce (sent
 * by the host to exactly that phone and that browser NodeId, after the QR existed).
 *
 * What it catches: a phone pointed at a QR other than the one on the person's own browser (a swapped
 * or relayed QR). That browser never receives the host nonce, so it shows no code or a different one.
 * Because the host nonce is created after the QR is drawn, nobody can pre-compute a QR whose code
 * collides with the victim's (six digits would otherwise fall to about a million tries).
 *
 * What it does not catch: a person who approves a stranger's screen without looking at their own
 * browser. The stranger's browser shows the matching code. Only the approval wording, the short
 * lifetime and revocation help there.
 */
@JvmInline
internal value class ComparisonCode private constructor(val digits: String) {
    override fun toString(): String = digits

    companion object {
        private const val DOMAIN = "meridian-join-code-v1"
        private const val MODULUS = 1_000_000L
        private const val DIGITS = 6
        private const val WORD_BYTES = 4
        private const val BYTE_BITS = 8
        private const val BYTE_MASK = 0xFF

        /** The code for this exact (host, browser, browser nonce, host nonce); fixed-width inputs, so no separators are needed. */
        fun of(host: JoinNodeId, request: JoinRequest, hostNonce: HostNonce): ComparisonCode {
            val input = DOMAIN.encodeToByteArray() + host.bytes() + request.browser.bytes() +
                request.nonce.bytes() + hostNonce.bytes()
            val word = Sha256.digest(input).take(WORD_BYTES)
                .fold(0L) { acc, byte -> (acc shl BYTE_BITS) or (byte.toLong() and BYTE_MASK.toLong()) }
            return ComparisonCode((word % MODULUS).toString().padStart(DIGITS, '0'))
        }
    }
}
