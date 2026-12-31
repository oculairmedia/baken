package ca.oculair.baken.util

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest

class NativeWatchesTest {
    private val calls = mutableListOf<String>()
    private val watches = NativeWatches()

    @Test
    fun everyWatcherIsStoppedAndClosedOnce() = runTest {
        watch("addr")
        watch("network")
        watches.stop()
        watches.stop()
        assertEquals(listOf("stop addr", "close addr", "stop network", "close network"), calls)
    }

    @Test
    fun aWatcherThatDoesNotStopIsClosedAndTheNextOneToo() = runTest {
        watch("stuck") { awaitCancellation() }
        watch("broken") { error("already gone") }
        watch("last")
        watches.stop()
        assertEquals(listOf("close stuck", "close broken", "stop last", "close last"), calls)
    }

    private fun watch(name: String, onStop: suspend () -> Unit = {}) = watches.add(
        stop = {
            onStop()
            calls += "stop $name"
        },
        close = { calls += "close $name" },
    )
}
