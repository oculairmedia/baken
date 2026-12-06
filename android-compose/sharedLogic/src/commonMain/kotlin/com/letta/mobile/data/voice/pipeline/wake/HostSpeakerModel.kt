package com.letta.mobile.data.voice.pipeline.wake

import com.letta.mobile.data.voice.host.client.HostVoiceLink
import com.letta.mobile.data.voice.speaker.ModelSpeakerVerifier
import com.letta.mobile.data.voice.speaker.SpeakerModelEnvironment
import com.letta.mobile.data.voice.speaker.SpeakerModels
import com.letta.mobile.data.voice.speaker.SpeakerVerifier
import com.letta.mobile.data.voice.speaker.SpeakerVerifierSource
import com.letta.mobile.data.voice.wake.assets.WakeWordAssetState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The pinned speaker model from the host, like the wake front end: fetched over `voice.v2.wake.asset` only
 * when [open] is called (the person set up their voice, or an enrolled device starts voice mode), checked
 * against [SpeakerModels.campPlus] and opened once.
 */
class HostSpeakerModel(link: HostVoiceLink, private val environment: SpeakerModelEnvironment) : SpeakerVerifierSource {
    private val assets = HostWakeAssets(link, environment.fileSystem, environment.directory, { true }) { listOf(SpeakerModels.campPlus) }
    private val mutex = Mutex()
    private var opened: ModelSpeakerVerifier? = null

    override fun ready(): SpeakerVerifier? = opened

    override suspend fun open(): SpeakerVerifier? = mutex.withLock {
        opened ?: load()?.also { opened = it }
    }

    private suspend fun load(): ModelSpeakerVerifier? = try {
        val state = assets.ensure(listOf(SpeakerModels.campPlus)) as? WakeWordAssetState.Ready
        val bytes = state?.assets?.handle(SpeakerModels.campPlus.id)?.bytes()
        bytes?.let { ModelSpeakerVerifier(environment.models.open(it)) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (expectedFailure: Exception) {
        null
    }
}
