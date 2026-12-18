package com.letta.mobile.ui.screens.config

import com.letta.mobile.data.runtime.supervisor.RuntimeHealth
import com.letta.mobile.data.settings.SettingsAction
import com.letta.mobile.data.settings.SettingsDrafts
import com.letta.mobile.data.settings.SettingsRow
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * letta-mobile-by4vm.110.7.1: Android has no way to end the on-device runtime, so the W7 checklist item
 * "forceRestart -> gaveUp" could not run. The debug Developer section carries a Stop action for it.
 */
class RuntimeStopActionTest {
    private val running = ConfigUiState(localRuntimeHealth = RuntimeHealth(active = true))
    private val vm = mockk<ConfigViewModel>(relaxed = true)

    private fun debugActions(debug: DeveloperDestinations?, state: ConfigUiState = running): List<SettingsAction> =
        developerSection(state, vm, debug).rows.filterIsInstance<SettingsRow.Actions>().flatMap { it.actions }

    private fun stopAction(state: ConfigUiState) =
        debugActions(DeveloperDestinations(onCanvasDebug = {}, onStopRuntime = {}), state).single { it.key == "dev-runtime-stop" }

    @Test
    fun theDebugDeveloperSectionHasAStopRuntimeActionThatEndsTheRuntime() {
        var stops = 0

        val stop = debugActions(DeveloperDestinations(onCanvasDebug = {}, onStopRuntime = { stops += 1 }))
            .single { it.key == "dev-runtime-stop" }
        assertEquals(0, stops)
        stop.run(SettingsDrafts(emptyMap()))

        assertEquals("Stop runtime (restart app to recover)", stop.label)
        assertEquals(1, stops)
    }

    @Test
    fun aReleaseDeveloperSectionHasNoStopRuntimeAction() {
        assertTrue(debugActions(debug = null).isEmpty())
    }

    @Test
    fun stopIsOfferedOnlyWhileTheRuntimeIsUp() {
        // Before first use or while starting, stopByUser() finds no server: the stop would be lost (CodeRabbit on #3129).
        assertFalse(stopAction(ConfigUiState()).enabled)
        assertTrue(stopAction(running).enabled)
    }
}
