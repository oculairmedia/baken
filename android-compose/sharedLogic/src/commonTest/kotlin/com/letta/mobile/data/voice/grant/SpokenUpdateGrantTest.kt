package com.letta.mobile.data.voice.grant

import com.letta.mobile.data.model.process.ProcessId
import com.letta.mobile.data.voice.audio.device.AudioDeviceId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SpokenUpdateGrantTest {
    private val scope = SpokenUpdateScope(ProcessId("task"), SpokenUpdateDeviceId("device"), AudioDeviceId("headset"))

    @Test
    fun grantMatchesOnlyExactScopeAndCanBeConsumedOnce() {
        val grant = SpokenUpdateGrant(scope)
        assertNull(grant.consume(scope.copy(taskId = ProcessId("other"))))
        assertNull(grant.consume(scope.copy(deviceId = SpokenUpdateDeviceId("other"))))
        assertNull(grant.consume(scope.copy(headsetId = AudioDeviceId("other"))))
        val consumed = assertNotNull(grant.consume(scope))
        assertNull(consumed.consume(scope))
    }

    @Test
    fun blankScopeIdentifiersAreRejected() {
        assertFailsWith<IllegalArgumentException> { scope.copy(headsetId = AudioDeviceId(" ")) }
    }

    @Test
    fun revocationDeniesConsumptionAndStopsPlayback() {
        val grant = SpokenUpdateGrant(scope)
        assertNull(grant.revoke().consume(scope))
        val consumed = assertNotNull(grant.consume(scope))
        assertEquals(
            SpokenUpdatePlaybackDecision.STOP,
            playbackDecision(
                consumed.revoke(),
                ProcessId("task"),
                SpokenUpdateDeviceId("device"),
                AudioDeviceId("headset"),
            ),
        )
    }

    @Test
    fun disconnectOrDifferentRouteStopsPlayback() {
        val consumed = assertNotNull(SpokenUpdateGrant(scope).consume(scope))
        assertEquals(
            SpokenUpdatePlaybackDecision.CONTINUE,
            playbackDecision(
                consumed,
                ProcessId("task"),
                SpokenUpdateDeviceId("device"),
                AudioDeviceId("headset"),
            ),
        )
        assertEquals(SpokenUpdatePlaybackDecision.STOP, playbackDecision(consumed, ProcessId("task"), SpokenUpdateDeviceId("device"), null))
        assertEquals(
            SpokenUpdatePlaybackDecision.STOP,
            playbackDecision(
                consumed,
                ProcessId("task"),
                SpokenUpdateDeviceId("device"),
                AudioDeviceId("speaker"),
            ),
        )
        assertEquals(
            SpokenUpdatePlaybackDecision.STOP,
            playbackDecision(
                consumed,
                ProcessId("task"),
                SpokenUpdateDeviceId("other"),
                AudioDeviceId("headset"),
            ),
        )
        assertEquals(
            SpokenUpdatePlaybackDecision.STOP,
            playbackDecision(
                consumed,
                ProcessId("other"),
                SpokenUpdateDeviceId("device"),
                AudioDeviceId("headset"),
            ),
        )
    }

    @Test
    fun availableGrantDoesNotStartPlaybackBeforeConsumption() {
        assertEquals(
            SpokenUpdatePlaybackDecision.STOP,
            playbackDecision(SpokenUpdateGrant(scope), ProcessId("task"), SpokenUpdateDeviceId("device"), AudioDeviceId("headset")),
        )
    }
}
