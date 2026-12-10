package com.letta.mobile.ui.window

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isUnspecified
import dev.nucleusframework.window.tao.v2.WindowGeometryProviderScope
import io.mockk.mockk
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Pins the size each desktop window asks Nucleus for. Nucleus names its preferred providers after the
 * side it measures, which makes the fixed and measured axes easy to swap, so these tests read the real
 * provider's size instead of trusting the names.
 */
class DesktopWindowSizeTest {

    // Nucleus only builds this scope inside a live window. The built-in providers return their size
    // without reading it, and a strict mock fails the test if a later Nucleus version starts to.
    private val scope = mockk<WindowGeometryProviderScope>()

    private fun requestedSize(width: Dp, height: Dp): DpSize =
        with(desktopWindowSize(width, height)) { scope.getSize() }

    @Test
    fun `a width-only window keeps its width and measures its height from the content`() {
        val size = requestedSize(width = 420.dp, height = Dp.Unspecified)

        assertEquals(420.dp, size.width)
        assertTrue(size.height.isUnspecified, "height should be measured from the content, was ${size.height}")
    }

    @Test
    fun `a height-only window keeps its height and measures its width from the content`() {
        val size = requestedSize(width = Dp.Unspecified, height = 300.dp)

        assertTrue(size.width.isUnspecified, "width should be measured from the content, was ${size.width}")
        assertEquals(300.dp, size.height)
    }

    @Test
    fun `a window with both sides keeps both`() {
        assertEquals(DpSize(800.dp, 600.dp), requestedSize(width = 800.dp, height = 600.dp))
    }

    @Test
    fun `a window with neither side measures both from the content`() {
        assertEquals(DpSize.Unspecified, requestedSize(width = Dp.Unspecified, height = Dp.Unspecified))
    }
}
