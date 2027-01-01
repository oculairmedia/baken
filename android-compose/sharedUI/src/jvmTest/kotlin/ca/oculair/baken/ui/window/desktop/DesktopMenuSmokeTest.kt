@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package ca.oculair.baken.ui.window.desktop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopMenuSmokeTest {
    @Test
    fun onlyExecutingPasteCountsAndSamplesOwnerFocus() {
        var focused = false
        val probe = MenuSmokeActions { focused }
        assertTrue(probe.paste.enabled)
        assertNull(probe.focusedAtPaste)
        assertEquals(0, probe.count)
        focused = true
        probe.paste.execute()
        assertEquals(1, probe.count)
        assertEquals(true, probe.focusedAtPaste)
        focused = false
        probe.paste.execute()
        assertEquals(2, probe.count)
        assertEquals(false, probe.focusedAtPaste)
    }
}
