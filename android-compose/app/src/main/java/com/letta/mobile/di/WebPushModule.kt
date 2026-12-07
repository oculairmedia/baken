package com.letta.mobile.di

import com.letta.mobile.channel.IncomingPushProcessor
import com.letta.mobile.channel.push.AndroidPushTransport
import com.letta.mobile.data.push.PushIngress
import com.letta.mobile.data.push.PushRegistrationAuthorizer
import com.letta.mobile.data.push.PushTransport
import com.letta.mobile.data.push.PushTransportStartup
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
internal interface WebPushModule {
    @Binds fun ingress(processor: IncomingPushProcessor): PushIngress
    @Binds fun authorizer(transport: AndroidPushTransport): PushRegistrationAuthorizer
    @Binds fun transport(transport: AndroidPushTransport): PushTransport
    @Binds fun startup(transport: AndroidPushTransport): PushTransportStartup
}
