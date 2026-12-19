package ca.oculair.baken.di.clientstore

import ca.oculair.baken.data.clientstore.BackgroundPushPreferences
import ca.oculair.baken.data.clientstore.SecurePushRegistrationStore
import ca.oculair.baken.data.push.PushRegistrationStore
import ca.oculair.baken.data.storage.SecureSettingsStore
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/** Binds device-owned Web Push storage to the Android encrypted backend. */
@Module
@InstallIn(SingletonComponent::class)
object PushClientStoreModule {
    @Provides
    @Singleton
    fun provideBackgroundPushPreferences(settings: SecureSettingsStore): BackgroundPushPreferences =
        BackgroundPushPreferences(settings)

    @Provides
    @Singleton
    fun providePushRegistrationStore(settings: SecureSettingsStore): PushRegistrationStore =
        SecurePushRegistrationStore(settings)
}
