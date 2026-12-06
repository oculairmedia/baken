package com.letta.mobile.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.letta.mobile.data.settings.SettingsRow
import com.letta.mobile.data.settings.SettingsStatus
import com.letta.mobile.data.settings.SettingsTone
import com.letta.mobile.data.voice.audio.AudioFrameSource
import com.letta.mobile.ui.chat.voice.rememberMicrophoneAccess
import com.letta.mobile.ui.chat.voice.rememberVoiceAudio
import com.letta.mobile.data.voice.speaker.EnrollmentProblem
import com.letta.mobile.data.voice.speaker.EnrollmentStep
import com.letta.mobile.data.voice.speaker.SpeakerEnrollment
import com.letta.mobile.data.voice.speaker.SpeakerVoice
import com.letta.mobile.sharedui.resources.Res
import com.letta.mobile.sharedui.resources.voice_settings_speaker
import com.letta.mobile.sharedui.resources.voice_settings_speaker_cancel
import com.letta.mobile.sharedui.resources.voice_settings_speaker_inconsistent
import com.letta.mobile.sharedui.resources.voice_settings_speaker_loading
import com.letta.mobile.sharedui.resources.voice_settings_speaker_off
import com.letta.mobile.sharedui.resources.voice_settings_speaker_on
import com.letta.mobile.sharedui.resources.voice_settings_speaker_phrase_1
import com.letta.mobile.sharedui.resources.voice_settings_speaker_phrase_2
import com.letta.mobile.sharedui.resources.voice_settings_speaker_phrase_3
import com.letta.mobile.sharedui.resources.voice_settings_speaker_phrase_4
import com.letta.mobile.sharedui.resources.voice_settings_speaker_prompt
import com.letta.mobile.sharedui.resources.voice_settings_speaker_record
import com.letta.mobile.sharedui.resources.voice_settings_speaker_recording
import com.letta.mobile.sharedui.resources.voice_settings_speaker_too_loud
import com.letta.mobile.sharedui.resources.voice_settings_speaker_too_quiet
import com.letta.mobile.sharedui.resources.voice_settings_speaker_too_short
import com.letta.mobile.sharedui.resources.voice_settings_speaker_unavailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

private val PHRASES = listOf(
    Res.string.voice_settings_speaker_phrase_1,
    Res.string.voice_settings_speaker_phrase_2,
    Res.string.voice_settings_speaker_phrase_3,
    Res.string.voice_settings_speaker_phrase_4,
)

/** Where setting up the person's voice stands; kept in memory only, with no audio. */
@Stable
private class SpeakerSetup(private val voice: SpeakerVoice, private val scope: CoroutineScope) {
    var enrollment: SpeakerEnrollment? by mutableStateOf(null)
    var loading: Boolean by mutableStateOf(false)
    var recording: Boolean by mutableStateOf(false)
    var problem: StringResource? by mutableStateOf(null)
    var accepted: Int by mutableStateOf(0)
    private var job: Job? = null

    fun start() {
        problem = null
        loading = true
        job = scope.launch {
            val opened = voice.enroll()
            loading = false
            if (opened == null) problem = Res.string.voice_settings_speaker_unavailable
            enrollment = opened
            accepted = 0
        }
    }

    fun record(microphone: AudioFrameSource) {
        val current = enrollment ?: return
        problem = null
        recording = true
        job = scope.launch {
            try {
                val step = current.add(SpeakerVoice.record(microphone))
                recording = false
                when (step) {
                    // Four prompted sentences; once three have passed, a failed fourth finishes with those.
                    is EnrollmentStep.Rejected -> if (current.complete) finish(current) else problem = textOf(step.problem)
                    is EnrollmentStep.Accepted -> {
                        accepted = step.accepted
                        if (step.accepted >= PHRASES.size) finish(current)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (expectedFailure: Exception) {
                recording = false
                problem = Res.string.voice_settings_speaker_too_short
            }
        }
    }

    fun finish(current: SpeakerEnrollment) {
        current.finish()?.let(voice::save)
        enrollment = null
    }

    /** Stops a setup in progress, or forgets the enrolled voice. */
    fun forget() {
        job?.cancel()
        enrollment?.finish()
        enrollment = null
        loading = false
        recording = false
        problem = null
        voice.forget()
    }

    private fun textOf(problem: EnrollmentProblem): StringResource = when (problem) {
        EnrollmentProblem.TOO_SHORT -> Res.string.voice_settings_speaker_too_short
        EnrollmentProblem.TOO_QUIET -> Res.string.voice_settings_speaker_too_quiet
        EnrollmentProblem.TOO_LOUD -> Res.string.voice_settings_speaker_too_loud
        EnrollmentProblem.INCONSISTENT -> Res.string.voice_settings_speaker_inconsistent
    }
}

/**
 * "Only my voice interrupts": one settings row. Turning it on sets up the person's voice: four prompted
 * sentences read in a quiet room (three are enough), each checked and turned into an embedding on this
 * device, then kept as one encrypted reference; the recordings are wiped at once. Turning it off forgets
 * the voice. Nothing here is sent anywhere; only the speaker model itself comes from the host.
 */
@Composable
internal fun SettingsScope.VoiceSpeakerRows(voice: SpeakerVoice) {
    val scope = rememberCoroutineScope()
    val setup = remember(voice) { SpeakerSetup(voice, scope) }
    val audio = rememberVoiceAudio()
    val permission = rememberMicrophoneAccess()
    val enrolled by voice.template.collectAsState()
    val enrollment = setup.enrollment
    val supporting = when {
        setup.loading -> stringResource(Res.string.voice_settings_speaker_loading)
        enrolled != null -> stringResource(Res.string.voice_settings_speaker_on)
        else -> stringResource(Res.string.voice_settings_speaker_off)
    }
    ToggleRow(
        SettingsRow.Toggle(
            key = VoiceSettingsKeys.SPEAKER,
            title = stringResource(Res.string.voice_settings_speaker),
            checked = enrolled != null || enrollment != null || setup.loading,
            supporting = supporting,
        ) { on -> if (on) setup.start() else setup.forget() },
    )
    setup.problem?.let { problem ->
        NoteRow(SettingsRow.Note(VoiceSettingsKeys.SPEAKER_STATUS, SettingsStatus(stringResource(problem), SettingsTone.Warning)))
    }
    if (enrollment == null) return
    val prompt = stringResource(PHRASES[setup.accepted.coerceAtMost(PHRASES.size - 1)])
    NoteRow(
        SettingsRow.Note(
            VoiceSettingsKeys.SPEAKER_PROMPT,
            SettingsStatus(stringResource(Res.string.voice_settings_speaker_prompt, setup.accepted + 1, PHRASES.size, prompt)),
        ),
    )
    val recordLabel = if (setup.recording) Res.string.voice_settings_speaker_recording else Res.string.voice_settings_speaker_record
    val record = {
        val microphone = audio?.microphone(SpeakerVoice.FORMAT)
        if (microphone != null) {
            if (permission.granted()) setup.record(microphone) else permission.request { granted -> if (granted) setup.record(microphone) }
        }
    }
    val actions = listOf(
        ActionButton(VoiceSettingsKeys.SPEAKER_RECORD, stringResource(recordLabel), record, primary = true, enabled = !setup.recording),
        ActionButton(VoiceSettingsKeys.SPEAKER_CANCEL, stringResource(Res.string.voice_settings_speaker_cancel), setup::forget),
    )
    ActionRow(VoiceSettingsKeys.SPEAKER_ACTIONS, actions)
}
