package ca.oculair.baken.data.node.devicejoin

import ca.oculair.baken.data.node.core.device.JoinDenied

internal const val CONTROL_BYTES = 1024
internal const val BOOTSTRAP_BYTES = 524_416
private const val ENVELOPE_BYTES = 256 * 1024
private const val MAX_ENVELOPES = 64
private val canonicalHex = Regex("[0-9a-f]+")

internal fun isJoinHex(text: String, length: Int): Boolean = text.length == length && canonicalHex.matches(text)

internal fun validateBootstrap(text: String) {
    checkBootstrapHeader(text)
    checkBootstrapEnvelopes(text)
}

private fun checkBootstrapHeader(text: String) {
    if (text.length !in 66..BOOTSTRAP_BYTES || text[64] != '\n') invalidBootstrap()
    for (index in 0 until 64) checkHexDigit(text[index])
}

private fun checkBootstrapEnvelopes(text: String) {
    var envelopes = 1
    var digits = 0
    for (index in 65 until text.length) {
        val character = text[index]
        if (character == '\n') {
            checkEnvelopeLength(digits)
            if (++envelopes > MAX_ENVELOPES) invalidBootstrap()
            digits = 0
        } else {
            checkHexDigit(character)
            digits++
        }
    }
    checkEnvelopeLength(digits)
    if (text.length - 64 - envelopes > ENVELOPE_BYTES * 2) invalidBootstrap()
}

private fun checkEnvelopeLength(digits: Int) {
    if (digits == 0 || digits % 2 != 0) invalidBootstrap()
}

private fun checkHexDigit(character: Char) {
    if (character !in '0'..'9' && character !in 'a'..'f') invalidBootstrap()
}

private fun invalidBootstrap(): Nothing = throw JoinDenied("INVALID_CHAIN")
