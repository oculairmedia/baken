package ca.oculair.baken.di

import ca.oculair.baken.platform.root.InMemoryRootShellAuditLogger
import ca.oculair.baken.platform.root.RootShellAuditLogger
import ca.oculair.baken.platform.root.RootShellBridge
import ca.oculair.baken.platform.root.SuRootShellBridge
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
    abstract fun bindRootShellBridge(impl: SuRootShellBridge): RootShellBridge

    @Binds
    @Singleton
    abstract fun bindRootShellAuditLogger(impl: InMemoryRootShellAuditLogger): RootShellAuditLogger
}
