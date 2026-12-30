package ca.oculair.baken.desktop

import ca.oculair.baken.ui.window.useNativePopupLayers
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopPopupLayersTest {
    @Test
    fun onlyNativeWaylandUsesInWindowLayers() {
        assertFalse(useNativePopupLayers("Linux", "wayland-1", null))
        assertFalse(useNativePopupLayers("Linux", null, "wayland"))
        assertTrue(useNativePopupLayers("Linux", "wayland-1", "x11"))
        assertTrue(useNativePopupLayers("Linux", null, null))
        assertTrue(useNativePopupLayers("Mac OS X", "wayland-1", null))
        assertTrue(useNativePopupLayers("Windows 11", "wayland-1", null))
    }
}
