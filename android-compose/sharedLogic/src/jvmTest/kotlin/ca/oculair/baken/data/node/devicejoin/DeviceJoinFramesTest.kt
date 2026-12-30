package ca.oculair.baken.data.node.devicejoin

import ca.oculair.baken.data.node.core.device.JoinDenied
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DeviceJoinFramesTest {
    @Test
    fun bootstrapBoundaries(): Unit {
        val genesis = "a".repeat(64)
        val maxDigits = 524_288
        val cases = listOf(
            Triple("64 first-line digits", "$genesis\n00", true),
            Triple("63 first-line digits", "${genesis.dropLast(1)}\n00", false),
            Triple("65 first-line digits", "${genesis}a\n00", false),
            Triple("lowercase hex", "$genesis\naf", true),
            Triple("uppercase first line", "${genesis.uppercase()}\naf", false),
            Triple("uppercase envelope", "$genesis\naF", false),
            Triple("64 envelopes", genesis + "\n00".repeat(64), true),
            Triple("65 envelopes", genesis + "\n00".repeat(65), false),
            Triple("even envelope", "$genesis\n00\n00", true),
            Triple("odd interior envelope", "$genesis\n0\n00", false),
            Triple("odd final envelope", "$genesis\n00\n0", false),
            Triple("empty interior envelope", "$genesis\n00\n\n00", false),
            Triple("empty final envelope", "$genesis\n00\n", false),
            Triple("no envelope", "$genesis\n", false),
            Triple("maximum digits", "$genesis\n" + "0".repeat(maxDigits), true),
            Triple("excess digits", "$genesis\n" + "0".repeat(maxDigits + 2), false),
            Triple("maximum frame", genesis + "\n00".repeat(63) + "\n" + "0".repeat(maxDigits - 126), true),
            Triple("overlong frame", genesis + "\n00".repeat(63) + "\n" + "0".repeat(maxDigits - 124), false),
        )
        for ((label, frame, accepted) in cases) {
            if (accepted) validateBootstrap(frame)
            else assertEquals("INVALID_CHAIN", assertFailsWith<JoinDenied>(label) { validateBootstrap(frame) }.outcome)
        }
    }
}
