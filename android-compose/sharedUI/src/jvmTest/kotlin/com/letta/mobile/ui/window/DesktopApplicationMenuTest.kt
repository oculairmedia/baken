package com.letta.mobile.ui.window

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopApplicationMenuTest {
    @Test
    fun nativeClicksUseLatestShellActionsUntilItsBindingEnds() {
        val owner = DesktopApplicationMenuOwner()
        val events = mutableListOf<String>()
        assertFalse(owner.isBound)
        var current = actions { events += "old" }
        val unbind = owner.bind { current }
        assertTrue(owner.isBound)
        current = actions { events += "current" }
        owner.actions?.onQuit?.invoke()
        unbind()
        owner.actions?.onQuit?.invoke()
        assertEquals(listOf("current"), events)
        assertFalse(owner.isBound)
    }

    @Test
    fun anOldShellCannotClearTheReplacement() {
        val owner = DesktopApplicationMenuOwner()
        val events = mutableListOf<String>()
        val unbindOld = owner.bind { actions { events += "old" } }
        val unbindCurrent = owner.bind { actions { events += "current" } }
        unbindOld()
        owner.actions?.onNewConversation?.invoke()
        unbindCurrent()
        assertEquals(listOf("current"), events)
        assertFalse(owner.isBound)
    }

    private fun actions(action: () -> Unit): DesktopApplicationMenuActions =
        DesktopApplicationMenuActions(action, action, action, action, action)
}
