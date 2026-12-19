package ca.oculair.baken.ui.chat.voice

import ca.oculair.baken.data.voice.audio.opus.LiveOpusCodec
import kotlin.test.Test
import kotlin.test.assertSame

class DesktopLiveCodecTest {
    @Test
    fun desktopSuppliesTheSharedLiveCodec() {
        assertSame(LiveOpusCodec, liveVoiceCodec)
    }
}
