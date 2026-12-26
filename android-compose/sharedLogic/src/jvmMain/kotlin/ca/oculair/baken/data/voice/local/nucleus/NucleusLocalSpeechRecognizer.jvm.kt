package ca.oculair.baken.data.voice.local.nucleus

import ca.oculair.baken.data.voice.local.LocalSpeechRecognizer
import dev.nucleusframework.speech.SpeechRecognition

/**
 * The device's own recogniser on the desktop: [NucleusLocalSpeechRecognizer] over Windows SAPI
 * dictation (always on-device) or macOS `SFSpeechRecognizer` (the platform's service, on-device
 * when it has the model). Linux has none, so it reports unavailable and voice mode listens on the
 * speech server. Windows needs a speech recognition language installed and microphone access for
 * desktop apps; macOS needs the app bundle's microphone and speech recognition usage descriptions.
 */
internal val desktopLocalSpeechRecognizer: LocalSpeechRecognizer by lazy {
    NucleusLocalSpeechRecognizer { SpeechRecognition.engineName == WINDOWS_SAPI }
}

private const val WINDOWS_SAPI = "windows-sapi"
