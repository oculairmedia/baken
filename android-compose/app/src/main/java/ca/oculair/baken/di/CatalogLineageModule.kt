package ca.oculair.baken.di

import ca.oculair.baken.data.chat.branch.CatalogLineage
import ca.oculair.baken.data.repository.iroh.catalogLineageLink
import ca.oculair.baken.data.transport.api.IChannelTransport
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * catalog-v1 §6.4: where each conversation came from, read from and recorded in the connected host's
 * catalog session tree. The chat asks the host to record a fork's parent when it makes one; the drawer
 * reads the parents for "Forked from". Nothing is kept on the device.
 */
@Module
@InstallIn(SingletonComponent::class)
object CatalogLineageModule {
    @Provides
    @Singleton
    fun provideCatalogLineage(transport: IChannelTransport): CatalogLineage = CatalogLineage { transport.catalogLineageLink() }
}
