package ca.oculair.baken.data.voice.audio.android

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import ca.oculair.baken.data.voice.audio.port.DeviceSpeech
import kotlinx.coroutines.CoroutineScope
import java.io.File
import java.util.Locale

internal class AndroidDeviceSpeech(context: Context, owner: CoroutineScope) :
    DeviceSpeech by FileSpeech(owner, { AndroidEngine(context, it) })

private class AndroidEngine(context: Context, ready: (Boolean) -> Unit) : SpeechEngine {
    private val engine = TextToSpeech(context) { ready(it == TextToSpeech.SUCCESS) }

    override fun language(locale: Locale) = engine.setLanguage(locale) >= TextToSpeech.LANG_AVAILABLE

    override fun voices() = engine.voices.orEmpty().map { SpeechVoice(it.name, it.locale, it.isNetworkConnectionRequired) }

    override fun select(name: String) {
        engine.voices.orEmpty().firstOrNull { it.name == name }?.let { engine.voice = it }
    }

    override fun write(text: String, speed: Float, file: File, done: (String, Boolean) -> Unit): Boolean {
        engine.setOnUtteranceProgressListener(Completion(done))
        engine.setSpeechRate(speed)
        return engine.synthesizeToFile(text, Bundle(), file, file.name) == TextToSpeech.SUCCESS
    }

    override fun stop() { engine.stop() }
    override fun shutdown() { engine.shutdown() }

    private class Completion(private val done: (String, Boolean) -> Unit) : UtteranceProgressListener() {
        override fun onStart(utterance: String) = Unit
        override fun onDone(utterance: String) {
            done(utterance, true)
        }

        @Deprecated("Required by Android")
        override fun onError(utterance: String) {
            done(utterance, false)
        }
    }
}
