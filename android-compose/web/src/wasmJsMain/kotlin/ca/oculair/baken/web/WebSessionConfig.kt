package ca.oculair.baken.web

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import ca.oculair.baken.data.chat.runtime.ChatSessionState
import ca.oculair.baken.data.model.LettaConfig
import kotlinx.coroutines.flow.MutableStateFlow

/** Rotate even when logout and login happen between two reads. Never put credentials in the shell key. */
internal class WebSessionConfig(initial: LettaConfig) : MutableState<LettaConfig> {
    private val current = mutableStateOf(initial)
    private val generation = mutableStateOf(0)
    var drafts = MutableStateFlow(ChatSessionState())
        private set
    val sessionKey: String get() = "${value.mode}|${value.serverUrl}|${generation.value}"

    override var value: LettaConfig
        get() = current.value
        set(next) {
            if (!current.value.sameAccount(next)) {
                drafts = MutableStateFlow(ChatSessionState())
                generation.value++
            }
            current.value = next
        }

    override fun component1() = value
    override fun component2(): (LettaConfig) -> Unit = { value = it }

    private fun LettaConfig.sameAccount(other: LettaConfig) =
        id == other.id && mode == other.mode && serverUrl == other.serverUrl && accessToken == other.accessToken
}
