package com.letta.mobile.di.clientstore

import com.letta.mobile.data.clientstore.BackgroundPushPreferences
import com.letta.mobile.data.clientstore.SecurePushRegistrationStore
import com.letta.mobile.data.push.PushRegistrationStore
import com.letta.mobile.data.storage.SecureSettingsStore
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
