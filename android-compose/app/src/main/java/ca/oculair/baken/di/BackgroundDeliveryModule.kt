package ca.oculair.baken.di

import ca.oculair.baken.channel.AndroidBackgroundPush
import ca.oculair.baken.platform.push.PhoneBackgroundDelivery
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
interface BackgroundDeliveryModule {
    @Binds
    fun backgroundPush(implementation: AndroidBackgroundPush): PhoneBackgroundDelivery
}
