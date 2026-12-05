package com.letta.mobile.data.voice.speaker

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ConversationalSpeakerFilterTest {
    @Test
    fun onlyFiniteScoresAtOrAboveAcceptanceThresholdAreAccepted() {
        val filter = ConversationalSpeakerFilter(0.4, 0.7)
        assertEquals(ConversationalSpeakerDecision.REJECT, filter.decide(0.39))
        assertEquals(ConversationalSpeakerDecision.UNCERTAIN, filter.decide(0.4))
        assertEquals(ConversationalSpeakerDecision.UNCERTAIN, filter.decide(0.69))
        assertEquals(ConversationalSpeakerDecision.ACCEPT, filter.decide(0.7))
        assertEquals(ConversationalSpeakerDecision.UNCERTAIN, filter.decide(Double.NaN))
        assertEquals(ConversationalSpeakerDecision.UNCERTAIN, filter.decide(Double.POSITIVE_INFINITY))
    }

    @Test
    fun requiresNonemptyUncertaintyBand() {
        assertFailsWith<IllegalArgumentException> { ConversationalSpeakerFilter(0.7, 0.7) }
    }
}
