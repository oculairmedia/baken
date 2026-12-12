package com.letta.mobile.ui.window

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.nucleusframework.window.tao.v2.WindowSizeProvider
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertEquals

/**
 * `desktopWindowSizeProvider` is what stands between an alert's content-sized window spec and
 * nucleus's strict providers: `WindowSizeProvider.Fixed` throws at construction for an
 * unspecified dimension, which killed every desktop alert (StopProcessConfirmDialog,
 * approvals, sign-in dialogs) at window composition.
 */
class DesktopWindowFrameTest {

    @Test
    fun aWindowWithBothDimensionsPicksFixed() {
        val provider = desktopWindowSizeProvider(1280.dp, 800.dp)
        assertEquals(WindowSizeProvider.Fixed(1280.dp, 800.dp)::class, provider::class)
    }

    @Test
    fun anUnspecifiedHeightPicksTheContentHeightProvider() {
        // AlertWindow opens DpSize(width, Dp.Unspecified); Fixed would throw here (see the canary below).
        val provider = desktopWindowSizeProvider(360.dp, Dp.Unspecified)
        assertEquals(WindowSizeProvider.PreferredHeight(360.dp)::class, provider::class)
    }

    @Test
    fun anUnspecifiedWidthPicksTheContentWidthProvider() {
        val provider = desktopWindowSizeProvider(Dp.Unspecified, 240.dp)
        assertEquals(WindowSizeProvider.PreferredWidth(240.dp)::class, provider::class)
    }

    @Test
    fun anUnspecifiedSizePicksTheUnconstrainedProvider() {
        val provider = desktopWindowSizeProvider(Dp.Unspecified, Dp.Unspecified)
        assertEquals(WindowSizeProvider.Unconstrained::class, provider::class)
    }

    @Test
    fun nucleusStillRejectsAnUnspecifiedDimensionInFixed() {
        // Canary for the upstream contract this mapping defends against: if nucleus ever starts
        // accepting Dp.Unspecified in Fixed, revisit whether the mapping is still needed.
        assertFailsWith<IllegalArgumentException> {
            WindowSizeProvider.Fixed(360.dp, Dp.Unspecified)
        }
    }
}
