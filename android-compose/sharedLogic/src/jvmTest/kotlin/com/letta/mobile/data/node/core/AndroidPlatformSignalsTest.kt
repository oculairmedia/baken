package com.letta.mobile.data.node.core

import com.letta.mobile.data.node.core.PlatformSignalsFixture.hears
import com.letta.mobile.data.node.core.PlatformSignalsFixture.name
import com.letta.mobile.data.node.core.PlatformSignalsFixture.orNull
import com.letta.mobile.data.node.core.PlatformSignalsFixture.steps
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive

/**
 * Android's platform signals against ffi-v1 F-20a and its fixture (`platform-signals-v1.json`): a
 * fake started state and fake default-network readings go through the shared rules
 * ([foregroundSignals], [networkChangesAfterFirstReading]) an Android node is given, and
 * [CorePlatformHooks] forwards them to a recording node, so each step checks what the node hears.
 */
class AndroidPlatformSignalsTest {
    @Test
    fun theNodeHearsEveryStartedStateAndDefaultNetworkChangeTheContractLists() {
        val cases = PlatformSignalsFixture.cases("android")
        assertTrue(cases.isNotEmpty(), "the fixture lists no android cases")
        cases.forEach { case -> runTest { play(case) } }
    }

    private fun TestScope.play(case: JsonObject) {
        val name = case.name()
        val started = Channel<Boolean>(Channel.UNLIMITED)
        // The default network's identity, or null while there is none.
        val defaultNetwork = Channel<String?>(Channel.UNLIMITED)
        val signals = PlatformSignals(
            foreground = foregroundSignals(started.receiveAsFlow()),
            networkChanges = networkChangesAfterFirstReading(defaultNetwork.receiveAsFlow()),
        )
        val heard = signals.hear(backgroundScope)
        runCurrent()
        assertEquals(emptyList<String>(), heard.events, "$name: heard before any step")
        case.steps().forEachIndexed { index, step ->
            val before = heard.events.size
            when {
                "started" in step -> started.trySend(step.getValue("started").jsonPrimitive.boolean)
                else -> defaultNetwork.trySend(step.getValue("defaultNetwork").orNull()?.jsonPrimitive?.content)
            }
            runCurrent()
            assertEquals(step.hears(), heard.events.drop(before), "$name: step $index $step")
        }
    }
}
