package com.letta.mobile.data.voice.grant

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SpokenUpdateGrantTest {
    private val scope = SpokenUpdateScope("task", "device", "headset")

    @Test
    fun grantMatchesOnlyExactScopeAndCanBeConsumedOnce() {
        val grant = SpokenUpdateGrant(scope)
        assertNull(grant.consume(scope.copy(taskId = "other")))
        assertNull(grant.consume(scope.copy(deviceId = "other")))
        assertNull(grant.consume(scope.copy(headsetId = "other")))
        val consumed = assertNotNull(grant.consume(scope))
        assertNull(consumed.consume(scope))
    }

    @Test
    fun blankScopeIdentifiersAreRejected() {
        assertFailsWith<IllegalArgumentException> { scope.copy(headsetId = " ") }
    }

    @Test
    fun revocationDeniesConsumptionAndStopsPlayback() {
        val grant = SpokenUpdateGrant(scope)
        assertNull(grant.revoke().consume(scope))
        val consumed = assertNotNull(grant.consume(scope))
        assertEquals(SpokenUpdatePlaybackDecision.STOP, playbackDecision(consumed.revoke(), "task", "device", "headset"))
    }

    @Test
    fun disconnectOrDifferentRouteStopsPlayback() {
        val consumed = assertNotNull(SpokenUpdateGrant(scope).consume(scope))
        assertEquals(SpokenUpdatePlaybackDecision.CONTINUE, playbackDecision(consumed, "task", "device", "headset"))
        assertEquals(SpokenUpdatePlaybackDecision.STOP, playbackDecision(consumed, "task", "device", null))
        assertEquals(SpokenUpdatePlaybackDecision.STOP, playbackDecision(consumed, "task", "device", "speaker"))
        assertEquals(SpokenUpdatePlaybackDecision.STOP, playbackDecision(consumed, "task", "other", "headset"))
        assertEquals(SpokenUpdatePlaybackDecision.STOP, playbackDecision(consumed, "other", "device", "headset"))
    }

    @Test
    fun availableGrantDoesNotStartPlaybackBeforeConsumption() {
        assertEquals(
            SpokenUpdatePlaybackDecision.STOP,
            playbackDecision(SpokenUpdateGrant(scope), "task", "device", "headset"),
        )
    }
}
