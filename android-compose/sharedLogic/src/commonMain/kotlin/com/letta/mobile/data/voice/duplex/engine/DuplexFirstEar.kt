package com.letta.mobile.data.voice.duplex.engine

import com.letta.mobile.data.voice.CapturedAudioHandle
import com.letta.mobile.data.voice.duplex.DuplexCall
import com.letta.mobile.data.voice.duplex.DuplexCallConfig
import com.letta.mobile.data.voice.duplex.DuplexCallParts
import com.letta.mobile.data.voice.duplex.DuplexStatus
import com.letta.mobile.data.voice.engine.VoiceEar
import com.letta.mobile.data.voice.engine.VoiceEarEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile

/**
 * The ear of a voice session that tries Alba first. Its first [listen] places a duplex call (built
 * fresh by [parts], so every call is a new one); while the call is live, Alba hears and speaks on her
 * own and the cascade loop sees a session that only listens. When the call cannot start (busy, no
 * handshake, unreachable, a setup error, a device that cannot run it) or the server ends it, [status]
 * says so and the session goes on with the [fallback] ear, the cascade's own, exactly as without Alba.
 * Cancelling the collection ends the call and releases everything it held.
 */
internal class DuplexFirstEar(
    private val parts: () -> DuplexCallParts,
    private val fallback: VoiceEar,
    private val status: MutableStateFlow<DuplexStatus?>,
    private val config: DuplexCallConfig = DuplexCallConfig(),
) : VoiceEar, AutoCloseable {
    @Volatile
    private var fellBack = false

    override fun listen(): Flow<VoiceEarEvent> = channelFlow {
        if (!fellBack) {
            runCall(this)
            fellBack = true
        }
        fallback.listen().collect { send(it) }
    }

    private suspend fun runCall(scope: CoroutineScope) {
        status.value = DuplexStatus.Connecting
        val call = DuplexCall(parts(), scope, config)
        val failure = call.start()
        if (failure != null) {
            status.value = DuplexStatus.FellBack(failure)
            return
        }
        val shown = scope.launch { call.view.collect { status.value = DuplexStatus.Live(it) } }
        try {
            call.ended.await()
            shown.cancel()
            status.value = DuplexStatus.Ended
        } finally {
            withContext(NonCancellable) {
                shown.cancel()
                call.end()
            }
        }
    }

    override fun commitTurn() = fallback.commitTurn()

    override fun setOutputActive(active: Boolean) = fallback.setOutputActive(active)

    override fun retry(handle: CapturedAudioHandle): Boolean = fallback.retry(handle)

    override fun close() {
        (fallback as? AutoCloseable)?.close()
    }
}
