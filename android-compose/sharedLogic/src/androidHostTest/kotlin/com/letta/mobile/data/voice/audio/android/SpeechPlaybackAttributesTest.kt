package com.letta.mobile.data.voice.audio.android

import android.media.AudioAttributes
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Which volume a spoken reply plays at. The assistant usage plays on the assistant stream, which the
 * volume keys do not move and which can be zero on the phone's speaker, so replies were silent.
 */
class SpeechPlaybackAttributesTest {
    @Test
    fun spokenRepliesPlayOnTheMediaStream() {
        assertEquals(AudioAttributes.USAGE_MEDIA, SPEECH_USAGE, "the volume keys set the media stream, not the assistant stream")
    }

    @Test
    fun spokenRepliesAreMarkedAsSpeech() {
        assertEquals(AudioAttributes.CONTENT_TYPE_SPEECH, SPEECH_CONTENT_TYPE)
    }
}
