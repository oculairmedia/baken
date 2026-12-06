package com.letta.mobile.ui.window

import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class DesktopWorkEnergyTest {
    @Test
    fun holdsOneLeaseAcrossProgressChangesAndClosesOnCompletionAndRemoval() = runComposeUiTest {
        val working = mutableStateOf(true)
        val mounted = mutableStateOf(true)
        val progress = mutableStateOf(0)
        val energy = FakeEnergy()
        setContent {
            if (mounted.value) {
                BasicText("Progress ${progress.value}")
                DesktopWorkEnergy(working.value, energy)
            }
        }

        runOnIdle {
            assertEquals(1, energy.acquired)
            progress.value = 50
        }
        runOnIdle {
            assertEquals(1, energy.acquired)
            assertEquals(0, energy.closed)
            working.value = false
        }
        runOnIdle {
            assertEquals(1, energy.closed)
            working.value = true
        }
        runOnIdle {
            assertEquals(2, energy.acquired)
            mounted.value = false
        }
        runOnIdle { assertEquals(2, energy.closed) }
    }

    private class FakeEnergy : DesktopEnergyPolicy {
        var acquired = 0
        var closed = 0

        override fun acquireSystemAwake(): AutoCloseable {
            acquired++
            return AutoCloseable { closed++ }
        }

        override fun setLightEfficiency(enabled: Boolean) = Unit
    }
}
