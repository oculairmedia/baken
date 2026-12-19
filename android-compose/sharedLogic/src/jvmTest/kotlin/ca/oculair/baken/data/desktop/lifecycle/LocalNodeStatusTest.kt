package ca.oculair.baken.data.desktop.lifecycle

import ca.oculair.baken.data.runtime.supervisor.RuntimeHealth
import ca.oculair.baken.data.settings.SettingsTone
import kotlin.test.Test
import kotlin.test.assertEquals

class LocalNodeStatusTest {
    @Test
    fun theChildAloneDoesNotMeanTheNodeIsServing() {
        val child = RuntimeHealth(active = true)
        assertEquals("Idle", localNodeStatus(false, child).value)
        assertEquals("Running", localNodeStatus(true, child).value)
        assertEquals(SettingsTone.Positive, localNodeStatus(true, child).tone)
    }

    @Test
    fun stoppingWaitingAndManualRecoveryHaveDistinctMessages() {
        assertEquals("Stopped", localNodeStatus(false, RuntimeHealth(stoppedByUser = true)).value)
        val restarting = localNodeStatus(true, RuntimeHealth(restartPending = true))
        assertEquals("Waiting for the local runtime to restart", restarting.value)
        val failed = localNodeStatus(true, RuntimeHealth(gaveUp = true, lastError = "private details"))
        assertEquals("Restart the local runtime to reconnect", failed.value)
        assertEquals(SettingsTone.Warning, failed.tone)
    }
}
