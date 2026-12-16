package com.letta.mobile.data.voice.local.nucleus

import com.letta.mobile.data.voice.local.LocalSpeechAvailability
import com.letta.mobile.data.voice.local.LocalSpeechRecognizer
import com.letta.mobile.data.voice.local.LocalRecognitionRequest
import com.letta.mobile.data.voice.local.LocalRecognizerSession
import dev.nucleusframework.speech.SpeechRecognition

/**
 * The device's own recogniser on the desktop: [NucleusLocalSpeechRecognizer] over Windows SAPI
 * dictation (always on-device) or macOS `SFSpeechRecognizer` (the platform's service, on-device
 * when it has the model). Linux has none, so it reports unavailable and voice mode listens on the
 * speech server. Windows needs a speech recognition language installed and microphone access for
 * desktop apps; macOS needs the app bundle's microphone and speech recognition usage descriptions.
 */
val desktopLocalSpeechRecognizer: LocalSpeechRecognizer by lazy {
    val sapi = NucleusLocalSpeechRecognizer { SpeechRecognition.engineName == WINDOWS_SAPI }
    MoonshineFallbackRecognizer(
        moonshine = MoonshineLocalSpeechRecognizer(),
        fallback = sapi,
    )
}

/** Uses offline Moonshine for configured English requests and retains the platform recognizer otherwise. */
private class MoonshineFallbackRecognizer(
    private val moonshine: LocalSpeechRecognizer,
    private val fallback: LocalSpeechRecognizer,
) : LocalSpeechRecognizer {
    override fun availability(language: String?): LocalSpeechAvailability =
        moonshine.availability(language).takeIf { it.available } ?: fallback.availability(language)

    override fun open(request: LocalRecognitionRequest): LocalRecognizerSession =
        if (moonshine.availability(request.language).available) moonshine.open(request) else fallback.open(request)
}

private const val WINDOWS_SAPI = "windows-sapi"
