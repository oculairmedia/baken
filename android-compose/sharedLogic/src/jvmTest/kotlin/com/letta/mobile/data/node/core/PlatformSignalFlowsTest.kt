package com.letta.mobile.data.node.core

import com.letta.mobile.core.ffi.NoHandle
import com.letta.mobile.core.ffi.PlatformEvents
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

class PlatformSignalFlowsTest {
    @Test
    fun networkCallbacksRegisterOnCollectionEmitAndUnregisterWhenTheCollectorLeaves() = runTest {
        val platform = FakeConnectivity()
        val seen = mutableListOf<Unit>()
        val collector = launch { networkChangeSignals(platform::register).collect { seen += it } }
        runCurrent()
        assertEquals(1, platform.registered)
        assertEquals(0, seen.size)

        platform.change()
        runCurrent()
        platform.change()
        runCurrent()
        assertEquals(2, seen.size)

        collector.cancel()
        runCurrent()
        assertEquals(1, platform.unregistered)
        assertEquals(null, platform.listener)
    }

    @Test
    fun foregroundReportsOnlyChanges() = runTest {
        val states = foregroundSignals(flowOf(false, false, true, true, false)).toList()

        assertEquals(listOf(false, true, false), states)
    }

    @Test
    fun theHooksForwardBothSignalsToTheCoreWhileAttached() = runTest {
        val platform = FakeConnectivity()
        val foreground = MutableStateFlow(false)
        val signals = PlatformSignals(foregroundSignals(foreground), networkChangeSignals(platform::register))
        val hooks = CorePlatformHooks({ ByteArray(32) }, signals, backgroundScope)
        val events = RecordingEvents()

        hooks.attach(events)
        runCurrent()
        foreground.value = true
        platform.change()
        runCurrent()
        assertEquals(listOf(false, true), events.foreground)
        assertEquals(1, events.networkChanges)

        hooks.detach()
        runCurrent()
        assertEquals(1, platform.unregistered)
    }

    private class FakeConnectivity {
        private var network = 0
        var listener: ((Int) -> Unit)? = null
        var registered = 0
        var unregistered = 0

        fun register(onChange: (Int) -> Unit): () -> Unit {
            registered++
            listener = onChange
            onChange(network)
            return {
                unregistered++
                listener = null
            }
        }

        fun change() = listener?.invoke(++network)
    }

    // No Rust object behind it: only the two overridden calls are made.
    private class RecordingEvents : PlatformEvents(NoHandle) {
        val foreground = mutableListOf<Boolean>()
        var networkChanges = 0

        override fun foregroundChanged(foreground: Boolean) {
            this.foreground += foreground
        }

        override fun networkChanged() {
            networkChanges++
        }
    }
}
