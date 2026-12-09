package com.letta.mobile.ui.chat.surface.composer

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InterruptCooldownTest {
    private var now = 0L
    private val cooldown = InterruptCooldown(nowMs = { now })

    @Test
    fun theFirstStopIsAdmitted() {
        assertTrue(cooldown.admit())
    }

    @Test
    fun aDoubleTapInsideTheCooldownIsIgnored() {
        cooldown.admit()
        now += INTERRUPT_COOLDOWN_MS - 1

        assertFalse(cooldown.admit(), "a second press within 1 s must not abort twice or force-clear")
    }

    @Test
    fun aDeliberateSecondPressAfterTheCooldownIsAdmitted() {
        cooldown.admit()
        now += INTERRUPT_COOLDOWN_MS

        assertTrue(cooldown.admit(), "the force-clear escape hatch stays reachable")
    }

    @Test
    fun anIgnoredPressDoesNotExtendTheWindow() {
        cooldown.admit()
        now += INTERRUPT_COOLDOWN_MS - 1
        cooldown.admit()
        now += 1

        assertTrue(cooldown.admit())
    }

    @Test
    fun admittedExactlyWhenTheCooldownHasPassedSinceTheLastAdmittedPress() = runBlocking<Unit> {
        checkAll(PropTestConfig(iterations = ITERATIONS, seed = SEED), Arb.list(Arb.long(0L..2_500L), 1..12)) { gaps ->
            var clock = 0L
            val gate = InterruptCooldown(nowMs = { clock })
            var lastAdmitted: Long? = null
            for (gap in gaps) {
                clock += gap
                val expected = lastAdmitted.let { it == null || clock - it >= INTERRUPT_COOLDOWN_MS }
                assertEquals(expected, gate.admit(), "gaps=$gaps")
                if (expected) lastAdmitted = clock
            }
        }
    }

    private companion object {
        const val ITERATIONS = 200
        const val SEED = 0xC001L
    }
}
