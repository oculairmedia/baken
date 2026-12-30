package ca.oculair.baken.data.node.joinwriter

import kotlin.test.Test
import kotlin.test.assertEquals

class DesktopJoinedOwnerShutdownTest {
    @Test
    fun normalExitAndShutdownHookCloseOnlyOnce(): Unit {
        var closes = 0
        val close = JoinedOwnerShutdown(AutoCloseable { closes++ })
        close.run()
        close.run()
        assertEquals(1, closes)
    }
}
