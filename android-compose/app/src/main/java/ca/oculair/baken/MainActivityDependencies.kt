package ca.oculair.baken

import ca.oculair.baken.crash.CrashReporter
import ca.oculair.baken.data.canvas.workspace.SharedNotebooks
import ca.oculair.baken.ui.canvas.plugin.CanvasDocumentViewerRegistry
import ca.oculair.baken.data.node.control.ExecutionPickerSource
import ca.oculair.baken.data.notify.AttentionPrefsRepository
import ca.oculair.baken.data.presence.ConversationRunRegistry
import ca.oculair.baken.data.repository.api.IAgentRepository
import ca.oculair.baken.data.runtime.AgentDefaultsRepository
import ca.oculair.baken.data.repository.api.ISettingsRepository
import ca.oculair.baken.data.repository.api.ISubagentRepository
import ca.oculair.baken.data.storage.SecureSettingsStore
import dagger.Lazy
import javax.inject.Inject
import dagger.hilt.android.scopes.ActivityScoped
import ca.oculair.baken.ui.screens.canvas.AndroidCanvasBoards

/**
 * Activity collaborators deferred behind [Lazy] so first composition shares the IO-warmed
 * settings/Keystore/agent graph instead of blocking on it during onCreate.
 * [crashReporter] is eager (the Application built it); [executionPickers] and [agentReplication] read the core node lazily.
 */
@ActivityScoped
class MainActivityDependencies @Inject constructor(
    private val lazySettingsRepository: Lazy<ISettingsRepository>,
    val crashReporter: CrashReporter,
    private val lazyAgentRepository: Lazy<IAgentRepository>,
    private val lazySecureSettingsStore: Lazy<SecureSettingsStore>,
    private val lazyConversationRunRegistry: Lazy<ConversationRunRegistry>,
    private val lazyAttentionPrefs: Lazy<AttentionPrefsRepository>,
    private val lazyAgentDefaults: Lazy<AgentDefaultsRepository>,
    private val lazyCanvasBoards: Lazy<AndroidCanvasBoards>,
    private val lazyCanvasViewers: Lazy<CanvasDocumentViewerRegistry>,
    private val lazySubagentRepository: Lazy<ISubagentRepository>,
    private val lazySharedNotebooks: Lazy<SharedNotebooks>,
    val executionPickers: ExecutionPickerSource,
    val agentReplication: ca.oculair.baken.data.node.placement.AgentReplicationSource,
) {
    val settingsRepository: ISettingsRepository get() = lazySettingsRepository.get()
    /** The roster and the per-agent settings the mascot identity registry is derived from. */
    val agentRepository: IAgentRepository get() = lazyAgentRepository.get()
    val secureSettingsStore: SecureSettingsStore get() = lazySecureSettingsStore.get()
    val conversationRunRegistry: ConversationRunRegistry get() = lazyConversationRunRegistry.get()
    /** letta-mobile-bzvro.27: per-agent notification mutes, for the drawer card's switch. */
    val attentionPrefs: AttentionPrefsRepository get() = lazyAttentionPrefs.get()
    /** letta-mobile-k5nbq.9: per-agent default cwd, the store the Iroh turn engine also reads. */
    val agentDefaults: AgentDefaultsRepository get() = lazyAgentDefaults.get()
    /** The window's activity-retained owner, shared with its navigation destination ViewModels. */
    val canvasOwner: AndroidCanvasBoards get() = lazyCanvasBoards.get()
    /** The same trusted notebook viewers used by canvas pages and shell note modules. */
    val canvasViewers: CanvasDocumentViewerRegistry get() = lazyCanvasViewers.get()

    /** The current session's subagent registry, where the shell's tasks modules list background tasks. */
    val subagentRepository: ISubagentRepository get() = lazySubagentRepository.get()
    val sharedNotebooks: SharedNotebooks get() = lazySharedNotebooks.get()
}
