package com.letta.mobile.ui.chat.voice

import com.letta.mobile.data.voice.audio.opus.LiveOpusCodec
import kotlin.test.Test
import kotlin.test.assertSame

class DesktopLiveCodecTest {
    @Test
    fun desktopSuppliesTheSharedLiveCodec() {
        assertSame(LiveOpusCodec, liveVoiceCodec)
    }
}
