package com.letta.mobile.data.voice.duplex.wire

/** Facts read from an Opus packet's TOC byte (RFC 6716 §3.1). */
object OpusPackets {
    private const val SILK_END = 12
    private const val HYBRID_END = 16
    private const val CONFIG_SHIFT = 3
    private const val CODE_MASK = 0x03
    private const val COUNT_MASK = 0x3F
    private const val SAMPLES_PER_MS = 48
    private const val CODE_TWO_FRAMES_A = 1
    private const val CODE_TWO_FRAMES_B = 2
    private const val CODE_ARBITRARY = 3
    private val silkTenthsMs = intArrayOf(100, 200, 400, 600)
    private val hybridTenthsMs = intArrayOf(100, 200)
    private val celtTenthsMs = intArrayOf(25, 50, 100, 200)

    /** How many 48 kHz samples [packet] decodes to; 0 for an empty or malformed packet. */
    fun samples48k(packet: ByteArray): Int {
        if (packet.isEmpty()) return 0
        val toc = packet[0].toInt() and 0xFF
        val config = toc ushr CONFIG_SHIFT
        val tenths = when {
            config < SILK_END -> silkTenthsMs[config % silkTenthsMs.size]
            config < HYBRID_END -> hybridTenthsMs[config % hybridTenthsMs.size]
            else -> celtTenthsMs[config % celtTenthsMs.size]
        }
        val frames = when (toc and CODE_MASK) {
            0 -> 1
            CODE_TWO_FRAMES_A, CODE_TWO_FRAMES_B -> 2
            CODE_ARBITRARY -> if (packet.size > 1) packet[1].toInt() and COUNT_MASK else 0
            else -> 0
        }
        return frames * tenths * SAMPLES_PER_MS / TENTHS
    }

    private const val TENTHS = 10
}
