package ca.oculair.baken.di

import android.content.Context
import ca.oculair.baken.data.local.AgentDao
import ca.oculair.baken.data.local.BugReportDao
import ca.oculair.baken.data.local.ConversationDao
import ca.oculair.baken.data.local.LettaDatabase
import ca.oculair.baken.data.local.RuntimeEventDao
import ca.oculair.baken.data.canvas.CanvasDocumentStore
import ca.oculair.baken.data.canvas.CanvasOpLog
import ca.oculair.baken.data.canvas.NotebookCanvasDocumentStore
import ca.oculair.baken.data.canvas.NotebookLocalStore
import ca.oculair.baken.data.canvas.notes.LocalNotebookNoteBackend
import ca.oculair.baken.data.canvas.notes.NotebookCanvasIdentity
import ca.oculair.baken.ui.canvas.notes.notebookCanvasViewers
import ca.oculair.baken.ui.canvas.plugin.CanvasDocumentViewerRegistry
import ca.oculair.baken.data.local.CanvasOpDao
import ca.oculair.baken.data.local.RoomCanvasOpLog
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {
    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): LettaDatabase {
        return LettaDatabase.getDatabase(context)
    }

    @Provides
    @Singleton
    fun provideTimelineLedgerDatabase(@ApplicationContext context: Context): ca.oculair.baken.data.local.TimelineLedgerDatabase =
        androidx.room.Room.databaseBuilder(
            context,
            ca.oculair.baken.data.local.TimelineLedgerDatabase::class.java,
            "timeline-ledger.db",
        ).addMigrations(
            ca.oculair.baken.data.local.TimelineLedgerDatabase.MIGRATION_1_2,
            ca.oculair.baken.data.local.TimelineLedgerDatabase.MIGRATION_2_3,
            ca.oculair.baken.data.local.TimelineLedgerDatabase.MIGRATION_3_4,
        ).build()

    @Provides
    @Singleton
    fun provideTimelineOwnership(@ApplicationContext context: Context): ca.oculair.baken.data.local.TimelineOwnershipAuthority =
        ca.oculair.baken.data.local.TimelineOwnershipAuthority(context.noBackupFilesDir.toPath().resolve("timeline-ownership"))

    @Provides
    @Singleton
    fun provideOwnedTimelineStorage(
        ledger: ca.oculair.baken.data.local.TimelineLedgerDatabase,
        authority: ca.oculair.baken.data.local.TimelineOwnershipAuthority,
    ): ca.oculair.baken.data.local.TimelineOwnedStorageFactory =
        ca.oculair.baken.data.local.TimelineOwnedStorageFactory(ledger, authority)

    // letta-mobile-g2ff0: DAOs returned directly here, but the LettaDatabase
    // singleton is the only thing that triggers Room.databaseBuilder.build().
    // Consumers (AgentRepository, ConversationRepository, etc.) take Lazy<T>
    // parameters and call .get() inside their existing repositoryScope.launch {}
    // blocks — so the DB init happens off the main thread, lazily, the first
    // time any DAO is actually accessed (typically on app foregrounding
    // navigation, not on Hilt graph resolution at app startup).
    @Provides
    fun provideAgentDao(database: LettaDatabase): AgentDao {
        return database.agentDao()
    }

    @Provides
    fun provideBugReportDao(database: LettaDatabase): BugReportDao {
        return database.bugReportDao()
    }

    @Provides
    fun provideConversationDao(database: LettaDatabase): ConversationDao {
        return database.conversationDao()
    }

    @Provides
    fun provideRuntimeEventDao(database: LettaDatabase): RuntimeEventDao {
        return database.runtimeEventDao()
    }


    @Provides
    @Singleton
    fun provideNotebookLocalStore(@ApplicationContext context: Context): NotebookLocalStore {
        val prefs = context.getSharedPreferences("notebook-identity", Context.MODE_PRIVATE)
        val peerId = prefs.getString("peer-id", null) ?: java.util.UUID.randomUUID().toString().also { id ->
            check(prefs.edit().putString("peer-id", id).commit()) { "Cannot persist notebook peer identity" }
        }
        val directory = context.filesDir.toPath().resolve("notebooks/documents")
        java.nio.file.Files.createDirectories(directory)
        return NotebookLocalStore(directory, peerId)
    }

    @Provides
    @Singleton
    fun provideCanvasDocumentStore(notebooks: NotebookLocalStore): CanvasDocumentStore =
        NotebookCanvasDocumentStore(notebooks)

    /** The canvas views: the core ones, and each canvas's note, since every Android canvas is a notebook. */
    @Provides
    @Singleton
    fun provideCanvasDocumentViewers(notebooks: NotebookLocalStore): CanvasDocumentViewerRegistry =
        notebookCanvasViewers(NotebookCanvasIdentity(notebooks), LocalNotebookNoteBackend(notebooks))

    @Provides
    fun provideCanvasOpDao(database: LettaDatabase): CanvasOpDao {
        return database.canvasOpDao()
    }

    /**
     * The canvas op log is the notebook document's write-ahead journal (letta-mobile-by4vm.22):
     * the notebook store owns the document, CanvasSession settles each op once it is stored.
     */
    @Provides
    @Singleton
    fun provideCanvasOpLog(dao: CanvasOpDao): CanvasOpLog {
        return RoomCanvasOpLog(dao)
    }
}
