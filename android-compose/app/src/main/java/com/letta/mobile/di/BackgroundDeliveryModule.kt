package com.letta.mobile.di

import com.letta.mobile.channel.AndroidBackgroundPush
import com.letta.mobile.platform.push.PhoneBackgroundDelivery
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
