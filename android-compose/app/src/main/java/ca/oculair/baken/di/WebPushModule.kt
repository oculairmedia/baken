package ca.oculair.baken.di

import ca.oculair.baken.channel.IncomingPushProcessor
import ca.oculair.baken.channel.push.AndroidPushTransport
import ca.oculair.baken.data.push.PushIngress
import ca.oculair.baken.data.push.PushRegistrationAuthorizer
import ca.oculair.baken.data.push.PushTransport
import ca.oculair.baken.data.push.PushTransportStartup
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
