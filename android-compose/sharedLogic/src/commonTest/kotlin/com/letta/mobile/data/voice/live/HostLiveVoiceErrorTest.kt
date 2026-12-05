package com.letta.mobile.data.voice.live

import com.letta.mobile.data.voice.VoiceErrorCode
import com.letta.mobile.data.voice.live.call.liveError
import kotlin.test.Test
import kotlin.test.assertEquals

class HostLiveVoiceErrorTest {
    @Test
    fun hostForbiddenIsAPermissionFailure() {
        assertEquals(VoiceErrorCode.PERMISSION_REQUIRED, liveError("forbidden"))
        assertEquals(VoiceErrorCode.REJECTED, liveError("unknown_error"))
    }
}
