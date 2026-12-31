package ca.oculair.baken.data.clientstore

import ca.oculair.baken.data.compaction.CompactionDismissals
import ca.oculair.baken.data.compaction.CompactionKey
import ca.oculair.baken.data.shellstate.channel.channelShellStateLink
import ca.oculair.baken.data.shellstate.shared.SharedShellState
import ca.oculair.baken.data.transport.api.IChannelTransport
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/** A session-local fallback for clients without a host document. */
fun compactionDismissals(transport: IChannelTransport?): CompactionDismissals =
    HostDismissals(transport?.let { SharedShellState(channelShellStateLink(it)) })

internal class HostDismissals(private val shell: SharedShellState?) : CompactionDismissals {
    private val memory = MutableStateFlow(emptyMap<CompactionKey, Boolean>())
    private val CompactionKey.entry get() = "appearance.context.$agentId.$conversationId"

    override suspend fun run() {
        shell?.run()
    }

    override fun saved(key: CompactionKey): Flow<Boolean?> =
        combine(memory, shell?.state ?: kotlinx.coroutines.flow.flowOf(null)) { local, document ->
            if (document?.supported != true) local[key]
            else (document.entries[key.entry]?.value as? JsonPrimitive)?.booleanOrNull
        }

    override suspend fun save(key: CompactionKey, critical: Boolean?) {
        if (shell == null || !shell.state.value.supported) {
            memory.update { if (critical == null) it - key else it + (key to critical) }
        } else if (critical == null) {
            shell.remove(key.entry)
        } else {
            shell.set(key.entry, JsonPrimitive(critical))
        }
    }
}
