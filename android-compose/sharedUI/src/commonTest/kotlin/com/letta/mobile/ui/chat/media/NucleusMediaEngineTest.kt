package com.letta.mobile.ui.chat.media

import com.letta.mobile.data.media.MediaEngineFailure
import com.letta.mobile.data.media.MediaSource
import dev.nucleusframework.mediaplayer.VideoPlayerError
import kotlin.test.Test
import kotlin.test.assertEquals

/** The translation [NucleusMediaEngine] does that needs no native engine: failures and inline URIs. */
class NucleusMediaEngineTest {
    @Test
    fun aCodecErrorIsUnsupportedAndEveryOtherErrorAFailure() {
        assertEquals(MediaEngineFailure.Unsupported, NucleusMediaEngine.failureOf(VideoPlayerError.CodecError("codec")))
        assertEquals(MediaEngineFailure.Failed, NucleusMediaEngine.failureOf(VideoPlayerError.NetworkError("offline")))
        assertEquals(MediaEngineFailure.Failed, NucleusMediaEngine.failureOf(VideoPlayerError.SourceError("missing")))
        assertEquals(MediaEngineFailure.Failed, NucleusMediaEngine.failureOf(VideoPlayerError.UnknownError("other")))
    }

    @Test
    fun inlineBytesBecomeADataUriOfTheirBareType() {
        assertEquals("data:audio/mpeg;base64,AAAA", inlineDataUri(MediaSource.Inline("AAAA", "audio/mpeg")))
    }

    @Test
    fun aTypeWithParametersCannotReshapeTheDataUri() {
        val uri = inlineDataUri(MediaSource.Inline("AAAA", "audio/mpeg;charset=x,evil"))
        assertEquals("data:application/octet-stream;base64,AAAA", uri)
    }
}
