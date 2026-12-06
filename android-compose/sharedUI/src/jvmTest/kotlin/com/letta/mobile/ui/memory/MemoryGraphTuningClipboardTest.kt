package com.letta.mobile.ui.memory

import com.letta.mobile.data.memory.graph.MemoryGraphTunings
import com.letta.mobile.ui.text.TextClipboard
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest

class MemoryGraphTuningClipboardTest {
    @Test
    fun copyWritesTheCurrentKotlinSourceToTheWindowClipboard() = runTest {
        val tunings = MemoryGraphTunings()
        val clipboard = TextClipboard()
        val actions = devActions(tunings, clipboard, this)
        tunings.set(tunings.current.value.copy(repulsion = 42f))

        actions.onCopy()
        testScheduler.advanceUntilIdle()

        assertEquals(MemoryGraphTunings.kotlinSource(tunings.current.value), clipboard.writes.single())
    }
}
