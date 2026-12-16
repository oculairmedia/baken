package com.letta.mobile.ui.settings

import com.letta.mobile.data.model.LettaConfig
import kotlin.test.Test
import kotlin.test.assertEquals

class SettingsConnectionContextTest {
    private val remote = LettaConfig("remote", LettaConfig.Mode.SELF_HOSTED, "wss://host")
    private val local = LettaConfig("local", LettaConfig.Mode.LOCAL, "")

    @Test
    fun mapsProducerShapesWithoutDuplicatingConnectionState() {
        assertEquals(
            SettingsConnectionPresentation.NoActiveNoSaved,
            SettingsConnectionContext(activeConfig = null).presentation,
        )
        assertEquals(
            SettingsConnectionPresentation.NoActiveWithSaved,
            SettingsConnectionContext(activeConfig = null, configs = listOf(remote)).presentation,
        )
        assertEquals(SettingsConnectionPresentation.Local, SettingsConnectionContext(local).presentation)
        assertEquals(SettingsConnectionPresentation.Remote, SettingsConnectionContext(remote).presentation)
    }

    @Test
    fun blankRemoteProducerDefaultIsFirstRunNotAConfiguredHost() {
        val blankRemote = remote.copy(serverUrl = "")
        assertEquals(SettingsConnectionPresentation.NoActiveNoSaved, SettingsConnectionContext(blankRemote).presentation)
    }

    @Test
    fun offlineRemoteRemainsConfigured() {
        // Live connectivity is owned by SettingsPageState.connection, not this producer mapping.
        assertEquals(SettingsConnectionPresentation.Remote, SettingsConnectionContext(remote).presentation)
    }

    @Test
    fun savedBackendsWithoutAnActiveOneRequireExplicitSwitching() {
        assertEquals(
            SettingsConnectionPresentation.NoActiveWithSaved,
            SettingsConnectionContext(activeConfig = null, configs = listOf(remote)).presentation,
        )
    }
}
