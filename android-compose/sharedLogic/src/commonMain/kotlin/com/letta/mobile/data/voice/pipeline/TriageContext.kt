package com.letta.mobile.data.voice.pipeline

import com.letta.mobile.data.voice.VoiceText
import com.letta.mobile.data.voice.VoiceTurnRef
import com.letta.mobile.data.voice.audio.AudioClip
import com.letta.mobile.data.voice.host.client.DeviceIntent
import com.letta.mobile.data.voice.host.client.turn.HostTurnRequest
import com.letta.mobile.data.voice.host.client.turn.HostTurnTarget
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/** Mints a turn's id: the idempotency key the host keeps the turn under. */
fun interface TurnIds {
    /** A fresh id. */
    fun next(): VoiceTurnRef

    /** Shared sources. */
    companion object {
        /** `voice-<uuid>`, as the contract names them. */
        @OptIn(ExperimentalUuidApi::class)
        val Random: TurnIds = TurnIds { VoiceTurnRef("voice-${Uuid.random()}") }
    }
}

/**
 * What a host turn carries beyond the words, read when a turn ends so it follows the page: who the
 * turn is for (the wake phrase that started the conversation, the chat in focus, or the primary
 * agent), and the turn it follows inside a bounded follow-up window.
 */
fun interface TriageContext {
    /** The request for turn [turn] that said [text]; [followUpOf] is the turn it follows inside a window, [audio] the clip the host asked for. */
    fun forTurn(turn: VoiceTurnRef, text: VoiceText, followUpOf: VoiceTurnRef?, audio: AudioClip?): HostTurnRequest

    /** Shared contexts. */
    companion object {
        /** Words only, for the primary agent. */
        val Primary: TriageContext = of { HostTurnTarget.Primary }

        /**
         * A context whose target is [target] and whose device intent is [intent], both read per turn; [selected] is told when the
         * host accepts a turn's device selection.
         */
        fun of(
            intent: () -> DeviceIntent = { DeviceIntent.NONE },
            selected: () -> Unit = {},
            target: () -> HostTurnTarget,
        ): TriageContext = TriageContext { turn, text, followUpOf, audio ->
            HostTurnRequest(turn, text, target(), followUpOf, audio, intent(), selected)
        }
    }
}
