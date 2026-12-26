package ca.oculair.baken.data.voice.local.nucleus

import android.content.Context
import android.os.Build
import android.speech.SpeechRecognizer
import ca.oculair.baken.data.voice.local.LocalSpeechRecognizer

/**
 * The device's own recogniser on Android: [NucleusLocalSpeechRecognizer], on-device where the
 * device has `SpeechRecognizer`'s on-device recogniser (API 31+), else the platform's recognition
 * service. Voice mode and dictation both listen through it. The Nucleus library declares
 * `RECORD_AUDIO`, the `RecognitionService` query and asks for the permission itself.
 */
internal fun androidLocalSpeechRecognizer(context: Context): LocalSpeechRecognizer {
    val app = context.applicationContext
    return NucleusLocalSpeechRecognizer {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && SpeechRecognizer.isOnDeviceRecognitionAvailable(app)
    }
}
