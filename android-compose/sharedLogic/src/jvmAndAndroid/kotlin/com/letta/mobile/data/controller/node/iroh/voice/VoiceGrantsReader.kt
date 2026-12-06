package com.letta.mobile.data.controller.node.iroh.voice

import com.letta.mobile.data.voice.host.HostVoiceGrants
import java.nio.file.Path
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Reads the shared grants from the same v1 setup file that voice routes write. */
internal class VoiceGrantsReader(private val persistence: VoiceSetupPersistence) {
    private val lock = Mutex()

    suspend fun get(): HostVoiceGrants = lock.withLock {
        persistence.read().setup?.grants ?: HostVoiceGrants()
    }

    companion object {
        fun forHost(stateDirectory: Path) = VoiceGrantsReader(
            FileVoiceSetupPersistence(stateDirectory.resolve("voice-setup.json")),
        )
    }
}
