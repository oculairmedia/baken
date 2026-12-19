package ca.oculair.baken.di

import ca.oculair.baken.data.presence.ConversationRunRegistry
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/** The app-wide run registry the chat view models feed and the mascots and lists read. */
@Module
@InstallIn(SingletonComponent::class)
object MascotModule {
    @Provides
    @Singleton
    fun provideConversationRunRegistry(): ConversationRunRegistry = ConversationRunRegistry()
}
