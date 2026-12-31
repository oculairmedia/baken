package ca.oculair.baken.di.clientstore

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import ca.oculair.baken.data.pairing.journey.provision.SetupFiles

@Module
@InstallIn(SingletonComponent::class)
object SetupFilesModule {
    @Provides
    fun files(@ApplicationContext context: Context) = SetupFiles(context.filesDir.resolve("setup-provider"))
}
