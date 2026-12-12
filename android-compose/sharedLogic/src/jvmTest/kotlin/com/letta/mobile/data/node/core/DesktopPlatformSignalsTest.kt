package com.letta.mobile.data.node.core

import com.letta.mobile.data.node.core.PlatformSignalsFixture.hears
import com.letta.mobile.data.node.core.PlatformSignalsFixture.name
import com.letta.mobile.data.node.core.PlatformSignalsFixture.orNull
import com.letta.mobile.data.node.core.PlatformSignalsFixture.steps
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.count
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The desktop's platform signals against ffi-v1 F-20a and its fixture (`platform-signals-v1.json`):
 * fake windows and a fake connectivity source feed [DesktopPlatformSignals], and [CorePlatformHooks]
 * forwards what it reports to a recording node, so each step checks exactly what the node hears.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DesktopPlatformSignalsTest {
    @Test
    fun theNodeHearsEveryWindowAndNetworkEventTheContractLists() {
        val cases = PlatformSignalsFixture.cases("desktop")
        assertTrue(cases.isNotEmpty(), "the fixture lists no desktop cases")
        cases.forEach { case -> runTest { play(case) } }
    }

    @Test
    fun aNodeStartedLaterHearsTheCurrentForegroundFirst() = runTest {
        val desktop = DesktopPlatformSignals(emptyFlow())
        val window = FakeWindow(backgroundScope, shown = true, minimized = false, focused = true)
        desktop.attach(window.presence)
        window.minimized.value = true
        window.focused.value = false

        val first = desktop.signals.hear(backgroundScope)
        runCurrent()
        val second = desktop.signals.hear(backgroundScope)
        runCurrent()
        window.minimized.value = false
        runCurrent()

        assertEquals(listOf("foreground false", "foreground true"), first.events)
        assertEquals(listOf("foreground false", "foreground true"), second.events)
    }

    @Test
    fun focusGainedBeforeTheFirstNodeSubscriptionIsRememberedUntilTheNextHide() = runTest {
        val desktop = DesktopPlatformSignals(emptyFlow())
        val window = FakeWindow(backgroundScope, shown = false, minimized = true, focused = false)
        desktop.attach(window.presence)
        window.focused.value = true
        runCurrent()

        val heard = desktop.signals.hear(backgroundScope)
        runCurrent()
        window.presence.visibilityRequested(false)
        runCurrent()

        assertEquals(listOf("foreground true", "foreground false"), heard.events)
    }

    @Test
    fun eachConnectivityChangeAfterTheFirstReadingIsANetworkChange() = runTest {
        val signals = DesktopPlatformSignals(flowOf(true, null, true, false, false, true)).signals

        assertEquals(2, signals.networkChanges.count())
    }

    @Test
    fun aSteadyConnectionReportsNoChange() = runTest {
        assertEquals(0, DesktopPlatformSignals(flowOf(true)).signals.networkChanges.count())
    }

    private fun TestScope.play(case: JsonObject) {
        val name = case.name()
        val readings = Channel<Boolean?>(Channel.UNLIMITED)
        val desktop = DesktopPlatformSignals(readings.receiveAsFlow())
        val heard = desktop.signals.hear(backgroundScope)
        runCurrent()
        assertEquals(emptyList<String>(), heard.events, "$name: heard before any step")
        var window: FakeWindow? = null
        case.steps().forEachIndexed { index, step ->
            val before = heard.events.size
            when {
                "attach" in step -> window = FakeWindow.of(backgroundScope, step.getValue("attach").jsonObject)
                    .also { desktop.attach(it.presence) }
                "detach" in step -> desktop.detach(checkNotNull(window).presence)
                "connected" in step -> readings.trySend(step.getValue("connected").orNull()?.jsonPrimitive?.boolean)
                else -> checkNotNull(window) { "$name: step $index needs a window" }.set(step)
            }
            runCurrent()
            assertEquals(step.hears(), heard.events.drop(before), "$name: step $index $step")
        }
    }

    /** A main window whose three inputs a test sets one at a time. */
    private class FakeWindow(scope: CoroutineScope, shown: Boolean, minimized: Boolean, focused: Boolean) {
        val minimized = MutableStateFlow(minimized)
        val focused = MutableStateFlow(focused)
        val presence = DesktopWindowPresence(scope, shown, this.minimized, this.focused)

        /** Sets the one input [step] names. */
        fun set(step: JsonObject) {
            val input = INPUTS.single { it in step }
            val value = step.getValue(input).jsonPrimitive.boolean
            when (input) {
                "shown" -> presence.visibilityRequested(value)
                "minimized" -> minimized.value = value
                else -> focused.value = value
            }
        }

        companion object {
            private val INPUTS = listOf("shown", "minimized", "focused")

            fun of(scope: CoroutineScope, start: JsonObject) =
                FakeWindow(scope, start.flag("shown"), start.flag("minimized"), start.flag("focused"))

            private fun JsonObject.flag(input: String) = getValue(input).jsonPrimitive.boolean
        }
    }
}
