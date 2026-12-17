package com.letta.mobile.web.data

import androidx.compose.runtime.MutableState
import com.letta.mobile.data.model.LettaConfig
import com.letta.mobile.data.pairing.PairedHost
import com.letta.mobile.data.pairing.PairedHostStore

/**
 * A paired host becomes the web's backend, kept across reloads in
 * [store] and switched to at once through [config]. No credential is kept: the invite was
 * one-time and the browser authenticates by its NodeId from then on.
 */
internal class WebPairedHostStore(
    private val config: MutableState<LettaConfig>,
    private val store: WebSettingsStore,
) : PairedHostStore {
    /** Nothing is written until the returned switch runs: the browser keeps one backend, saved and active together. */
    override suspend fun saveInactive(host: PairedHost): () -> Unit = stage(host)

    override suspend fun saveAndActivate(host: PairedHost) = stage(host).invoke()

    /** Commit in one browser turn after the final identity check and before leaving the sign-in page. */
    fun stage(host: PairedHost): () -> Unit {
        val original = config.value
        val paired = original.copy(mode = LettaConfig.Mode.SELF_HOSTED, serverUrl = host.serverUrl, accessToken = null)
        return {
            check(config.value === original) { "Backend selection changed during sign-in" }
            store.savePairedBackend(paired)
            config.value = paired
        }
    }
}
