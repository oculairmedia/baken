package ca.oculair.baken.di

import ca.oculair.baken.platform.root.NoopRootShellBridge
import ca.oculair.baken.platform.root.RootShellBridge
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class RootShellBridgeModule {
    @Binds
    @Singleton
    abstract fun bindRootShellBridge(impl: NoopRootShellBridge): RootShellBridge
}
