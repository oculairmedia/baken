package com.letta.mobile.data.node.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.flow.count
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest

class DesktopPlatformSignalsTest {
    @Test
    fun eachConnectivityChangeAfterTheFirstReadingIsANetworkChange() = runTest {
        val signals = desktopPlatformSignals(flowOf(true, null, true, false, false, true))

        assertEquals(2, signals.networkChanges.count())
    }

    @Test
    fun aSteadyConnectionReportsNoChange() = runTest {
        assertEquals(0, desktopPlatformSignals(flowOf(true)).networkChanges.count())
    }

    @Test
    fun theDesktopNodeIsAlwaysInTheForeground() = runTest {
        assertEquals(listOf(true), desktopPlatformSignals(flowOf()).foreground.toList())
    }
}
