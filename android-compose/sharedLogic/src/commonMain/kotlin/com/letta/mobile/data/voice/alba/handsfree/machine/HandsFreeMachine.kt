package com.letta.mobile.data.voice.alba.handsfree.machine

import com.letta.mobile.data.voice.alba.handsfree.HandsFreeMode
import com.letta.mobile.data.voice.alba.handsfree.input.HandsFreeInput

/**
 * The hands-free engine of the prototype (`engine.ts`) as a pure function from (model, input) to
 * (model, effects): wake, capture, triage, direct answer or live call, follow-up, auto end. Nothing
 * here suspends, reads a clock (time arrives as the milliseconds of each microphone frame) or touches
 * an engine; the driver runs the effects and feeds back their results as inputs.
 */
internal object HandsFreeMachine {
    /** Applies [input] to [model]. */
    fun reduce(model: HandsFreeModel, input: HandsFreeInput): HandsFreeStep = when (input) {
        is HandsFreeInput.Mic -> onMic(model, input)
        is HandsFreeInput.SettingsChanged -> HandsFreeStep(model.copy(settings = input.settings.validated()))
        is HandsFreeInput.AlbaSaid, is HandsFreeInput.HelperPending, is HandsFreeInput.UtteranceClassified,
        HandsFreeInput.KeepTalking, HandsFreeInput.CallConnected, HandsFreeInput.MicGateOpened,
        is HandsFreeInput.CallEnded, is HandsFreeInput.DirectDone,
        -> CallRules.on(model, input)
        is HandsFreeInput.TriageDone, is HandsFreeInput.TriageFailed, is HandsFreeInput.TurnDone,
        HandsFreeInput.WakeDetected, is HandsFreeInput.TapToAsk,
        -> TurnRules.on(model, input)
        else -> LifecycleRules.on(model, input)
    }

    private fun onMic(model: HandsFreeModel, input: HandsFreeInput.Mic): HandsFreeStep = when (model.mode) {
        HandsFreeMode.ARMED -> TurnRules.armedFrame(model, input)
        HandsFreeMode.FOLLOWUP -> TurnRules.followUpFrame(model, input)
        HandsFreeMode.CAPTURING -> TurnRules.captureFrame(model, input)
        HandsFreeMode.LIVE -> CallRules.liveFrame(model, input)
        else -> HandsFreeStep(model)
    }
}
