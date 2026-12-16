package com.letta.mobile.data.voice.contract

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.voice.host.v2.base.CallSample
import com.letta.mobile.data.voice.host.v2.base.VoiceTurnId
import com.letta.mobile.data.voice.host.v2.base.WakeModelId
import io.kotest.property.Arb
import io.kotest.property.arbitrary.Codepoint
import io.kotest.property.arbitrary.alphanumeric
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.string
import io.kotest.property.arbitrary.uuid
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.list

/** Generators of contract values; every generated value is valid by construction. */
internal object VoiceContractArbs {
    /** A non-negative integer sample position, up to about 10 years of 24 kHz audio. */
    val sample: Arb<CallSample> = Arb.long(0L..MAX_SAMPLE).map { CallSample(it) }

    /** A non-empty alphanumeric id. */
    private val token: Arb<String> = Arb.string(1..24, Codepoint.alphanumeric())

    /** A client-minted turn id. */
    val turnId: Arb<VoiceTurnId> = Arb.uuid().map { VoiceTurnId("voice-$it") }

    /** A catalog model id within the id rule. */
    val modelId: Arb<WakeModelId> = Arb.bind(Arb.string(1..1, Codepoint.alphanumeric()), Arb.string(0..30, Codepoint.alphanumeric())) { a, b ->
        WakeModelId(a + b)
    }

    /** An agent id. */
    val agentId: Arb<AgentId> = token.map { AgentId("agent-$it") }

    /** A Realtime item id. */
    val itemId: Arb<String> = token.map { "item_$it" }

    private const val MAX_SAMPLE = 24_000L * 60 * 60 * 24 * 365 * 10
}

/** A list of exactly [size] values of [element]. */
internal fun <T> Arb.Companion.list3(element: Arb<T>, size: Int): Arb<List<T>> =
    io.kotest.property.arbitrary.list(element, size..size)
