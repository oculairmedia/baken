package com.letta.mobile.ui.chat.voice

import com.letta.mobile.data.voice.duplex.DuplexStartFailure
import com.letta.mobile.data.voice.duplex.DuplexStatus
import com.letta.mobile.data.voice.duplex.wire.HelperStage
import com.letta.mobile.sharedui.resources.Res
import com.letta.mobile.sharedui.resources.voice_duplex_busy
import com.letta.mobile.sharedui.resources.voice_duplex_checking
import com.letta.mobile.sharedui.resources.voice_duplex_connecting
import com.letta.mobile.sharedui.resources.voice_duplex_ended
import com.letta.mobile.sharedui.resources.voice_duplex_live
import com.letta.mobile.sharedui.resources.voice_duplex_played
import com.letta.mobile.sharedui.resources.voice_duplex_refused
import com.letta.mobile.sharedui.resources.voice_duplex_spoken
import com.letta.mobile.sharedui.resources.voice_duplex_unavailable
import org.jetbrains.compose.resources.StringResource

/**
 * The one line voice mode shows above the prompt for an Alba duplex session: connecting, on the
 * call, the lookup stage the server reports (checking, telling, told, could not confirm), or why it
 * fell back to the cascade. Null when there is nothing to say.
 */
internal fun duplexNoticeText(status: DuplexStatus?): StringResource? = when (status) {
    null -> null
    DuplexStatus.Connecting -> Res.string.voice_duplex_connecting
    DuplexStatus.Ended -> Res.string.voice_duplex_ended
    is DuplexStatus.FellBack ->
        if (status.reason == DuplexStartFailure.BUSY) Res.string.voice_duplex_busy else Res.string.voice_duplex_unavailable
    is DuplexStatus.Live -> when (status.view.helper) {
        HelperStage.CHECKING, HelperStage.READY -> Res.string.voice_duplex_checking
        HelperStage.SPOKEN -> Res.string.voice_duplex_spoken
        HelperStage.PLAYED -> Res.string.voice_duplex_played
        HelperStage.REFUSED, HelperStage.FAILED -> Res.string.voice_duplex_refused
        else -> Res.string.voice_duplex_live
    }
}
