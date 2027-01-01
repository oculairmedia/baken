package ca.oculair.baken.ui.window

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.tokens.desktop.DesktopWindowTokens
import dev.nucleusframework.window.tao.TaoMonitor
import dev.nucleusframework.window.tao.v2.Screen
import dev.nucleusframework.window.tao.v2.WindowGeometryProviderScope
import dev.nucleusframework.window.tao.v2.WindowMetrics
import dev.nucleusframework.window.tao.v2.WindowScreenProviderScope
import dev.nucleusframework.window.tao.v2.WindowSizeProvider
import io.mockk.every
import io.mockk.mockk
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Pins where a desktop window is placed before its content is measured. An alert window gives only a
 * width; Nucleus hands the position provider that size with an unspecified (NaN) height while it
 * resolves the initial bounds, and centring that crashed the app.
 */
class DesktopWindowPlacementTest {

    private val fallback = DpSize(420.dp, 200.dp)

    // Nucleus only builds this scope inside a live window; centring reads only the screen's bounds.
    private val scope = run {
        val screen = mockk<Screen> { every { bounds } returns DpRect(0.dp, 0.dp, 1000.dp, 800.dp) }
        val metrics = mockk<WindowMetrics> { every { this@mockk.screen } returns screen }
        mockk<WindowGeometryProviderScope> { every { windowMetrics } returns metrics }
    }

    private fun placed(size: DpSize): DpOffset = with(CenteredBeforeMeasure(fallback)) { scope.getPosition(size) }

    @Test
    fun anAuxiliaryWindowUsesTheOwnerScreenOrFallsBackWhenUnplugged() {
        val primary = mockk<Screen> { every { id } returns "primary" }
        val owner = mockk<Screen> { every { id } returns "owner" }
        val monitors = mockk<WindowScreenProviderScope> {
            every { screens } returns listOf(primary, owner)
            every { defaultScreen } returns primary
            every { primaryScreen } returns primary
        }
        val connected = mockk<TaoMonitor> { every { id } returns "owner" }
        val unplugged = mockk<TaoMonitor> { every { id } returns "unplugged" }
        assertEquals(primary, with(desktopScreen(null)) { monitors.getScreen() })
        assertEquals(owner, with(desktopScreen(connected)) { monitors.getScreen() })
        assertEquals(primary, with(desktopScreen(unplugged)) { monitors.getScreen() })
    }

    @Test
    fun `an alert window whose height is still to be measured is centred for the fallback height`() {
        val requested = with(desktopWindowSize(420.dp, Dp.Unspecified)) { scope.getSize() }

        assertEquals(DpOffset(290.dp, 300.dp), placed(requested))
    }

    @Test
    fun `a window whose width is still to be measured is centred for the fallback width`() {
        assertEquals(DpOffset(290.dp, 250.dp), placed(DpSize(Dp.Unspecified, 300.dp)))
    }

    @Test
    fun `a window with neither side known is centred as the fallback`() {
        val requested = with(WindowSizeProvider.Unconstrained) { scope.getSize() }

        assertEquals(DpOffset(290.dp, 300.dp), placed(requested))
    }

    @Test
    fun `a window with both sides is centred for its own size`() {
        assertEquals(DpOffset(100.dp, 100.dp), placed(DpSize(800.dp, 600.dp)))
    }

    @Test
    fun `only the unmeasured sides take the fallback`() {
        assertEquals(DpSize(500.dp, 200.dp), placementSize(DpSize(500.dp, Dp.Unspecified), fallback))
        assertEquals(DpSize(420.dp, 300.dp), placementSize(DpSize(Dp.Unspecified, 300.dp), fallback))
        assertEquals(fallback, placementSize(DpSize.Unspecified, fallback))
        assertEquals(DpSize(800.dp, 600.dp), placementSize(DpSize(800.dp, 600.dp), fallback))
    }

    @Test
    fun `a pop-out window is centred for the alert's own width`() {
        // ui.window keeps its own copy so it never imports the shared theme (a package cycle); this pins them equal.
        assertEquals(LettaDimens.Pane.alertWidth, DesktopWindowTokens.alertPlacementWidth)
    }
}
