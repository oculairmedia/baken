package ca.oculair.baken.ui.chat.voice

import ca.oculair.baken.data.voice.VoiceErrorCode
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.voice_device_engine
import ca.oculair.baken.sharedui.resources.voice_device_language
import ca.oculair.baken.sharedui.resources.voice_device_speaking
import ca.oculair.baken.sharedui.resources.voice_device_recognition
import ca.oculair.baken.sharedui.resources.voice_error_audio
import ca.oculair.baken.sharedui.resources.voice_error_microphone
import ca.oculair.baken.sharedui.resources.voice_error_speaker
import ca.oculair.baken.sharedui.resources.voice_error_generic
import ca.oculair.baken.sharedui.resources.voice_error_insecure
import ca.oculair.baken.sharedui.resources.voice_error_invalid
import ca.oculair.baken.sharedui.resources.voice_error_not_delivered
import ca.oculair.baken.sharedui.resources.voice_error_busy
import ca.oculair.baken.sharedui.resources.voice_error_device_not_selected
import ca.oculair.baken.sharedui.resources.voice_error_permission_required
import ca.oculair.baken.sharedui.resources.voice_error_rejected
import ca.oculair.baken.sharedui.resources.voice_error_run_failed
import ca.oculair.baken.sharedui.resources.voice_error_timed_out
import ca.oculair.baken.sharedui.resources.voice_error_unattributed
import ca.oculair.baken.sharedui.resources.voice_error_unauthorized
import ca.oculair.baken.sharedui.resources.voice_error_unreachable
import ca.oculair.baken.sharedui.resources.voice_error_unresolved
import org.jetbrains.compose.resources.StringResource

private val audioFailures = setOf(
    VoiceErrorCode.UNAVAILABLE,
    VoiceErrorCode.PREPARATION_FAILED,
    VoiceErrorCode.UNSUPPORTED_FORMAT,
    VoiceErrorCode.BUSY,
)

private val errorTexts = mapOf(
    VoiceErrorCode.MICROPHONE_UNAVAILABLE to Res.string.voice_error_microphone,
    VoiceErrorCode.PLAYBACK_FAILED to Res.string.voice_error_speaker,
    VoiceErrorCode.DEVICE_ENGINE to Res.string.voice_device_engine,
    VoiceErrorCode.DEVICE_LANGUAGE to Res.string.voice_device_language,
    VoiceErrorCode.DEVICE_SPEAKING to Res.string.voice_device_speaking,
    VoiceErrorCode.DEVICE_RECOGNITION to Res.string.voice_device_recognition,
    VoiceErrorCode.PERMISSION_REQUIRED to Res.string.voice_error_permission_required,
    VoiceErrorCode.BUSY to Res.string.voice_error_busy,
    VoiceErrorCode.DEVICE_NOT_SELECTED to Res.string.voice_error_device_not_selected,
    VoiceErrorCode.UNREACHABLE to Res.string.voice_error_unreachable,
    VoiceErrorCode.UNRESOLVED to Res.string.voice_error_unresolved,
    VoiceErrorCode.TIMED_OUT to Res.string.voice_error_timed_out,
    VoiceErrorCode.UNAUTHORIZED to Res.string.voice_error_unauthorized,
    VoiceErrorCode.INSECURE_TRANSPORT to Res.string.voice_error_insecure,
    VoiceErrorCode.INVALID_ENDPOINT to Res.string.voice_error_invalid,
    VoiceErrorCode.REJECTED to Res.string.voice_error_rejected,
    VoiceErrorCode.NOT_DELIVERED to Res.string.voice_error_not_delivered,
    VoiceErrorCode.UNATTRIBUTED to Res.string.voice_error_unattributed,
    VoiceErrorCode.RUN_FAILED to Res.string.voice_error_run_failed,
)

/** The plain-language sentence for a voice failure [code]; shared by the strip and the Voice settings. */
internal fun voiceErrorText(code: VoiceErrorCode): StringResource = errorTexts[code]
    ?: if (code in audioFailures) Res.string.voice_error_audio else Res.string.voice_error_generic
