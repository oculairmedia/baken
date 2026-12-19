package ca.oculair.baken.di.clientstore

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import ca.oculair.baken.data.clientstore.hostAppearanceOver
import ca.oculair.baken.data.shellstate.HostAppearance
import ca.oculair.baken.data.shellstate.channel.channelShellStateLink
import ca.oculair.baken.data.storage.DataStoreSettingsPreferencesStore
import ca.oculair.baken.data.clientstore.LegacyAppearanceStore
import ca.oculair.baken.data.storage.SecureSettingsStore
import ca.oculair.baken.data.transport.api.IChannelTransport
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Provider
import javax.inject.Singleton

/**
 * The person's appearance on the host (the shell state document), over the session's channel transport. The
 * transport is resolved on first use: it depends on the settings repository this feeds, so asking for it here would
 * be a cycle. The device keeps a disposable mirror of the document and its old local theme choices until migrated.
 */
@Module
@InstallIn(SingletonComponent::class)
object HostAppearanceModule {
    @Provides
    @Singleton
    fun provideHostAppearance(
        dataStore: DataStore<Preferences>,
        secureSettingsStore: SecureSettingsStore,
        transport: Provider<IChannelTransport>,
    ): HostAppearance {
        return hostAppearanceOver(
            link = channelShellStateLink { transport.get() },
            store = secureSettingsStore,
            legacy = LegacyAppearanceStore(DataStoreSettingsPreferencesStore(dataStore)),
        )
    }
}
