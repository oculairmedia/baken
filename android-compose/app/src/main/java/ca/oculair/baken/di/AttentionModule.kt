package ca.oculair.baken.di

import ca.oculair.baken.data.notify.AttentionPrefsRepository
import ca.oculair.baken.data.notify.StoredAttentionPrefs
import ca.oculair.baken.data.storage.SecureSettingsStore
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/** letta-mobile-bzvro.27: per-agent notification mutes, kept in the app's settings store. */
@Module
@InstallIn(SingletonComponent::class)
object AttentionModule {
    @Provides
    @Singleton
    fun provideAttentionPrefs(store: SecureSettingsStore): AttentionPrefsRepository = StoredAttentionPrefs(store)
}
