package com.letta.mobile.data.transport.iroh

import com.letta.mobile.data.voice.host.client.LiveVoiceStream
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first

internal suspend fun openIrohLiveVoiceStream(ready: Flow<IrohConnectionHandle?>, alpn: String): LiveVoiceStream? {
    require(alpn == HostVoiceV2Wire.LIVE_ALPN)
    val open = ready.first()?.openConnection ?: return null
    val connection = open(alpn.encodeToByteArray())
    var attached = false
    val stream = try {
        connection.openBi().also {
            // QUIC exposes the stream to acceptBi only after the opener writes a frame.
            // Unknown Realtime events are ignored; audio and session.update wait for session.created.
            IrohFrameCodec.write(it.send(), """{"type":"voice.attach"}""", LIVE_FRAME_LIMIT)
            attached = true
        }
    } finally {
        if (!attached) connection.close()
    }
    return object : LiveVoiceStream {
        override val frames: Flow<String> = channelFlow {
            IrohFrameCodec.readAll(stream.recv(), maxFrameBytes = LIVE_FRAME_LIMIT, maxReassembledBytes = LIVE_FRAME_LIMIT) {
                send(it)
            }
        }
        override suspend fun send(frame: String) = IrohFrameCodec.write(stream.send(), frame, LIVE_FRAME_LIMIT)
        override suspend fun close() { connection.close() }
    }
}

private const val LIVE_FRAME_LIMIT = 1024 * 1024
