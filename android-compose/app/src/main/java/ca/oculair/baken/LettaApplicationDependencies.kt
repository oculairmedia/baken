package ca.oculair.baken

import ca.oculair.baken.crash.CrashReporter
import ca.oculair.baken.data.canvas.NotebookLocalStore
import ca.oculair.baken.data.session.ProcessScope
import ca.oculair.baken.startup.AppStartupCoordinator
import ca.oculair.baken.util.EncryptedPrefsHelper
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope

/**
 * Constructor-injected Application collaborators.
 *
 * `@HiltAndroidApp` cannot take a constructor; the Application field-injects
 * this facade so production logic stays constructor-testable (letta-mobile-l2ew9.2).
 *
 * [encryptedPrefsHelper] is retained as a constructor dep so Hilt eagerly
 * creates the syf4 static-bridge singleton during Application injection.
 */
@Singleton
class LettaApplicationDependencies @Inject constructor(
    val crashReporter: CrashReporter,
    val appStartupCoordinator: AppStartupCoordinator,
    @Suppress("unused") val encryptedPrefsHelper: EncryptedPrefsHelper,
    // Eager process owner: UI and relay resolve the same repository for the app lifetime.
    val notebookLocalStore: NotebookLocalStore,
    /** The process-lifetime scope; the flight record's writer runs in it. */
    @param:ProcessScope val processScope: CoroutineScope,
)
