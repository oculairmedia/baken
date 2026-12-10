package com.letta.mobile.data.node.core

import com.letta.mobile.core.ffi.NoHandle
import com.letta.mobile.core.ffi.PlatformEvents
import com.letta.mobile.data.controller.node.iroh.FixedIrohSecretKeyStore
import java.io.File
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The desktop's platform signals against ffi-v1 F-20a and its fixture (`platform-signals-v1.json`):
 * fake windows and a fake connectivity source feed [DesktopPlatformSignals], and [CorePlatformHooks]
 * forwards what it reports to a recording [PlatformEvents], so each step checks exactly what the
 * node hears.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DesktopPlatformSignalsTest {
    @Test
    fun theNodeHearsEveryWindowAndNetworkEventTheContractLists() {
        val cases = fixture.getValue("cases").jsonArray.map { it.jsonObject }
        assertTrue(cases.isNotEmpty(), "the fixture lists no cases")
        cases.forEach { case -> runTest { play(case) } }
    }

    @Test
    fun aNodeStartedLaterHearsTheCurrentForegroundFirst() = runTest {
        val desktop = DesktopPlatformSignals(emptyFlow())
        val window = FakeWindow(shown = true, minimized = false, focused = true)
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
    fun eachConnectivityChangeAfterTheFirstReadingIsANetworkChange() = runTest {
        val signals = DesktopPlatformSignals(flowOf(true, null, true, false, false, true)).signals

        assertEquals(2, signals.networkChanges.count())
    }

    @Test
    fun aSteadyConnectionReportsNoChange() = runTest {
        assertEquals(0, DesktopPlatformSignals(flowOf(true)).signals.networkChanges.count())
    }

    private fun TestScope.play(case: JsonObject) {
        val name = case.getValue("name").jsonPrimitive.content
        val readings = Channel<Boolean?>(Channel.UNLIMITED)
        val desktop = DesktopPlatformSignals(readings.receiveAsFlow())
        val heard = desktop.signals.hear(backgroundScope)
        runCurrent()
        assertEquals(emptyList<String>(), heard.events, "$name: heard before any step")
        var window: FakeWindow? = null
        case.getValue("steps").jsonArray.map { it.jsonObject }.forEachIndexed { index, step ->
            val before = heard.events.size
            when {
                "attach" in step -> window = FakeWindow.of(step.getValue("attach").jsonObject).also { desktop.attach(it.presence) }
                "detach" in step -> desktop.detach(checkNotNull(window).presence)
                "connected" in step -> readings.trySend(step.getValue("connected").reading())
                else -> checkNotNull(window) { "$name: step $index needs a window" }.set(step)
            }
            runCurrent()
            val expected = step.getValue("hears").jsonArray.map { it.jsonPrimitive.content }
            assertEquals(expected, heard.events.drop(before), "$name: step $index $step")
        }
    }

    /** A connectivity reading: connected or not, or null when unknown. */
    private fun JsonElement.reading(): Boolean? = if (this is JsonNull) null else jsonPrimitive.boolean

    /** A node's hooks over these signals, attached from [scope]: what the node hears, in order. */
    private fun PlatformSignals.hear(scope: CoroutineScope): RecordingEvents =
        RecordingEvents().also { CorePlatformHooks(FixedIrohSecretKeyStore(ByteArray(KEY_BYTES)), this, scope).attach(it) }

    /** A main window whose three inputs a test sets one at a time. */
    private class FakeWindow(shown: Boolean, minimized: Boolean, focused: Boolean) {
        val shown = MutableStateFlow(shown)
        val minimized = MutableStateFlow(minimized)
        val focused = MutableStateFlow(focused)
        val presence = DesktopWindowPresence(this.shown, this.minimized, this.focused)

        /** Sets the one input [step] names. */
        fun set(step: JsonObject) {
            val input = INPUTS.single { it in step }
            val value = step.getValue(input).jsonPrimitive.boolean
            when (input) {
                "shown" -> shown.value = value
                "minimized" -> minimized.value = value
                else -> focused.value = value
            }
        }

        companion object {
            fun of(start: JsonObject) = FakeWindow(start.flag("shown"), start.flag("minimized"), start.flag("focused"))

            private fun JsonObject.flag(input: String) = getValue(input).jsonPrimitive.boolean
        }
    }

    /** The node's side of [CorePlatformHooks]: every report, in order, as the fixture spells it. */
    private class RecordingEvents : PlatformEvents(NoHandle) {
        val events = mutableListOf<String>()

        override fun foregroundChanged(foreground: Boolean) {
            events += "foreground $foreground"
        }

        override fun networkChanged() {
            events += "network"
        }
    }

    private companion object {
        const val KEY_BYTES = 32
        val INPUTS = listOf("shown", "minimized", "focused")

        val fixture: JsonObject = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
            .map { File(it, "docs/reference/contracts/ffi/platform-signals-v1.json") }
            .first { it.isFile }
            .readText()
            .let { Json.parseToJsonElement(it).jsonObject }
    }
}
