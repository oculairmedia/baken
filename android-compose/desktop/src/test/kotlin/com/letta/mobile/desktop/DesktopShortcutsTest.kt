package com.letta.mobile.desktop

import com.letta.mobile.desktop.plugin.view.AwtChord
import com.letta.mobile.desktop.plugin.view.cefChord
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DesktopShortcutsTest {
    @Test
    fun cefKeyCodesBecomeAwtChords() {
        val ctrl = 1 shl 2
        val shift = 1 shl 1
        assertEquals(AwtChord(KeyEvent.VK_K, InputEvent.CTRL_DOWN_MASK), cefChord('K'.code, ctrl))
        assertEquals(
            AwtChord(KeyEvent.VK_CLOSE_BRACKET, InputEvent.CTRL_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK),
            cefChord(0xDD, ctrl or shift),
        )
        assertEquals(AwtChord(KeyEvent.VK_COMMA, InputEvent.CTRL_DOWN_MASK), cefChord(0xBC, ctrl))
        assertNull(cefChord('K'.code, shift), "typing is not a chord")
    }
}
