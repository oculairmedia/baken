package ca.oculair.baken.data.node.devicejoin

import ca.oculair.baken.data.node.core.device.JoinDenied

internal const val CONTROL_BYTES = 1024
internal const val BOOTSTRAP_BYTES = 524_416
private const val ENVELOPE_BYTES = 256 * 1024
private const val MAX_ENVELOPES = 64
private val canonicalHex = Regex("[0-9a-f]+")

internal fun isJoinHex(text: String, length: Int): Boolean = text.length == length && canonicalHex.matches(text)

internal fun validateBootstrap(text: String) {
    fun reject(): Nothing = throw JoinDenied("INVALID_CHAIN")
    if (text.length > BOOTSTRAP_BYTES || text.length <= 65 || text[64] != '\n') reject()
    var count = 0
    var digits = 0
    var total = 0
    for (index in text.indices) {
        val character = text[index]
        if (index == 64) continue
        if (character == '\n') {
            if (digits == 0 || digits % 2 != 0 || ++count >= MAX_ENVELOPES) reject()
            digits = 0
        } else {
            if (character !in '0'..'9' && character !in 'a'..'f') reject()
            if (index > 64) {
                digits++
                total++
            }
        }
    }
    if (digits == 0 || digits % 2 != 0 || total > ENVELOPE_BYTES * 2) reject()
}
