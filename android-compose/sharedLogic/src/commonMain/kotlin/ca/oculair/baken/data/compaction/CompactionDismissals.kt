package ca.oculair.baken.data.compaction

import kotlinx.coroutines.flow.Flow

/** Conversation warning acknowledgements scoped to one host. */
interface CompactionDismissals {
    /** True for the critical warning, false for the first warning, null for neither. */
    fun saved(key: CompactionKey): Flow<Boolean?>

    /** A successful compaction clears the acknowledgement with null. */
    suspend fun save(key: CompactionKey, critical: Boolean?)

    /** Follow host changes while the chat is visible. */
    suspend fun run()
}
