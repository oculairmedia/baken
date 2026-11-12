package com.letta.mobile.data.pairing.join

/** Shared values for the join prototype tests; bytes are fixed so vectors are reproducible. */
internal object JoinFixtures {
    const val NOW_SEC = 1_800_000_000L
    val host: JoinNodeId = checkNotNull(JoinNodeId.parse("11".repeat(32)))
    val otherHost: JoinNodeId = checkNotNull(JoinNodeId.parse("33".repeat(32)))
    val browser: JoinNodeId = checkNotNull(JoinNodeId.parse("22".repeat(32)))
    val nonce: JoinNonce = checkNotNull(JoinNonce.of(counting(from = 0)))
    val otherNonce: JoinNonce = checkNotNull(JoinNonce.of(counting(from = 1)))
    val hostNonce: HostNonce = checkNotNull(HostNonce.of(counting(from = 100)))
    val request = JoinRequest(browser, "Chrome on Windows", nonce, NOW_SEC)

    /** Sixteen bytes counting up from [from]. */
    fun counting(from: Int): ByteArray {
        val bytes = ByteArray(JoinRandom.BYTES)
        for (index in bytes.indices) bytes[index] = (from + index).toByte()
        return bytes
    }
}
