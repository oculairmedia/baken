package com.letta.mobile.ui.chat.surface.timeline.rows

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

class AnsweredApprovalMaskTest {
    private var now = 0L
    private val mask = AnsweredApprovalMask(nowMs = { now })

    @Test
    fun anUnansweredGateIsNotMasked() {
        assertFalse(mask.isMasked(GATE))
        assertEquals(0L, mask.remainingMs(GATE))
    }

    @Test
    fun anAnsweredGateStaysMaskedForTheWholeWindow() {
        mask.record(GATE)
        now += ANSWERED_APPROVAL_MASK_MS - 1

        assertTrue(mask.isMasked(GATE), "a stale pending frame inside the window must not re-show the card")
        assertEquals(1L, mask.remainingMs(GATE))
    }

    @Test
    fun theMaskLapsesAtTheEndOfTheWindow() {
        mask.record(GATE)
        now += ANSWERED_APPROVAL_MASK_MS

        assertFalse(mask.isMasked(GATE), "an answer the host never took shows its card again")
    }

    @Test
    fun answeringOneGateLeavesTheNextGateOfTheSameRequestActionable() {
        mask.record(GATE)

        assertFalse(mask.isMasked(OTHER_GATE))
    }

    @Test
    fun expireKeepsALiveMaskAndDropsALapsedOne() {
        mask.record(GATE)
        mask.expire(GATE)
        assertTrue(mask.isMasked(GATE))

        now += ANSWERED_APPROVAL_MASK_MS
        mask.expire(GATE)
        now = 0L
        assertFalse(mask.isMasked(GATE), "an expired entry is gone, not merely out of its window")
    }

    @Test
    fun answeringAgainRestartsTheWindow() {
        mask.record(GATE)
        now += ANSWERED_APPROVAL_MASK_MS - 1
        mask.record(GATE)
        now += ANSWERED_APPROVAL_MASK_MS - 1

        assertTrue(mask.isMasked(GATE))
    }

    @Test
    fun maskedExactlyWhileLessThanTheWindowHasPassedSinceTheLastAnswer() = runBlocking<Unit> {
        checkAll(PropTestConfig(iterations = ITERATIONS, seed = SEED), Arb.list(Arb.long(0L..20_000L), 1..8)) { gaps ->
            var clock = 0L
            val property = AnsweredApprovalMask(nowMs = { clock })
            var lastAnswer = 0L
            gaps.forEachIndexed { index, gap ->
                clock += gap
                if (index % 2 == 0) {
                    property.record(GATE)
                    lastAnswer = clock
                }
                assertEquals(clock - lastAnswer < ANSWERED_APPROVAL_MASK_MS, property.isMasked(GATE), "gaps=$gaps")
                assertTrue(property.remainingMs(GATE) in 0L..ANSWERED_APPROVAL_MASK_MS)
            }
        }
    }

    private companion object {
        const val GATE = "approval-1#call-1"
        const val OTHER_GATE = "approval-1#call-2"
        const val ITERATIONS = 200
        const val SEED = 0x5EEDL
    }
}
