package com.letta.mobile.data.chat.sentruns

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class IdentifiedPipelineSendTest {
    @Test
    fun aFailureBeforeAcceptanceReachesTheCallerAndLeavesThePipelineScopeRunning() = runTest {
        val scope = CoroutineScope(Job() + UnconfinedTestDispatcher(testScheduler))
        val pipeline = IdentifiedPipelineSend(scope, { "otid-1" }, {}, { null }) { _, _, _ ->
            error("refused before acceptance")
        }
        val send = pipeline.binding(SentRunLedger())

        val failure = assertFailsWith<IllegalStateException> { send.sendIdentified("hello") }
        assertEquals("refused before acceptance", failure.message)
        assertTrue(scope.isActive)
    }

    @Test
    fun oneSendReusesItsIdentityWhenSteeringIsUnsupportedAndFallsBack() = runTest {
        var sequence = 0
        val pipeline = IdentifiedPipelineSend(
            backgroundScope, { "otid-${++sequence}" }, {}, { null },
        ) { _, _, identity ->
            assertEquals("otid-1", identity.probeOtid())
            assertEquals("otid-1", identity.nextOtid())
            assertEquals("otid-1", identity.nextOtid())
        }

        assertEquals(SentMessageId("otid-1"), pipeline.binding(SentRunLedger()).sendIdentified("hello"))
        assertEquals(1, sequence)
    }

    @Test
    fun probingAloneDoesNotAcceptAnInput() = runTest {
        val pipeline = IdentifiedPipelineSend(backgroundScope, { "probe" }, {}, { null }) { _, _, identity ->
            assertEquals("probe", identity.probeOtid())
        }
        assertEquals(null, pipeline.binding(SentRunLedger()).sendIdentified("hello"))
    }

    @Test
    fun concurrentSendsKeepTheirOwnIdentityAndRefusalWhileOneAcknowledgementIsHeld() = runTest {
        var sequence = 0
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val pipeline = IdentifiedPipelineSend(
            backgroundScope,
            { "otid-${++sequence}" },
            {},
            { null },
        ) { text, _, identity ->
            val otid = identity.nextOtid()
            if (text == "voice") {
                firstStarted.complete(Unit)
                releaseFirst.await()
            } else {
                identity.refuse(otid)
            }
        }
        val send = pipeline.binding(SentRunLedger())

        val voice = async { send.sendIdentified("voice") }
        firstStarted.await()
        val text = async { send.sendIdentified("text") }
        assertEquals(null, text.await())
        releaseFirst.complete(Unit)

        assertEquals(SentMessageId("otid-1"), voice.await())
        assertEquals(2, sequence)
    }
}
