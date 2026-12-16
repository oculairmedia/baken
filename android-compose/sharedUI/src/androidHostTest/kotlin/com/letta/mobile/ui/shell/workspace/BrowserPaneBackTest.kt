package com.letta.mobile.ui.shell.workspace

import org.junit.Assert.assertEquals
import org.junit.Test

class BrowserPaneBackTest {
    @Test
    fun backTraversesHistoryThenClosesPane() {
        var history = 2
        var closes = 0
        repeat(3) { press ->
            handleBrowserPaneBack({ history > 0 }, { history-- }, { closes++ })
            assertEquals((1 - press).coerceAtLeast(0), history)
            assertEquals(if (press == 2) 1 else 0, closes)
        }
    }

    @Test
    fun backAtInitialPageClosesWithoutNavigating() {
        var closes = 0
        handleBrowserPaneBack({ false }, { error("No history to navigate") }, { closes++ })
        assertEquals(1, closes)
    }
}
