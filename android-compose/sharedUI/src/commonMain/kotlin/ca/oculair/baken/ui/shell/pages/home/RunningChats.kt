package ca.oculair.baken.ui.shell.pages.home

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import ca.oculair.baken.data.home.FleetRecentConversation
import ca.oculair.baken.data.home.UNTITLED_CONVERSATION
import ca.oculair.baken.ui.mascot.LocalMascotRegistry
import kotlin.time.Instant

/** The chats running [now], and the ones the pill was last drawn from. */
internal class RunningChats(now: List<FleetRecentConversation>, shown: List<FleetRecentConversation>) {
    /** A run that ended between drawing and tap still opens the chat that was shown. */
    val targets: List<FleetRecentConversation> = now.ifEmpty { shown }
}

internal fun runningTap(
    chats: RunningChats,
    agent: String,
    navigation: HomePageNavigation,
    showList: (List<FleetRecentConversation>) -> Unit,
) {
    val targets = chats.targets
    when (targets.size) {
        0 -> navigation.onOpenAgent(agent)
        1 -> navigation.onOpenConversation(targets.single())
        else -> showList(targets)
    }
}

@Composable
internal fun runningAction(page: HomePageScope): () -> Unit {
    val presence = LocalMascotRegistry.current.presence
    val fleet = page.state.fleet
    val agents = fleet.agents.filter { it.running }
    val shown = remember(agents.map { it.agentId }) { mutableStateOf(emptyList<FleetRecentConversation>()) }
    fun current() = agents.flatMap { agent ->
        presence[agent.agentId]?.runningChats.orEmpty().map { (id, since) ->
            val time = Instant.fromEpochMilliseconds(since)
            val title = fleet.conversationTitles[id].orEmpty().ifBlank { UNTITLED_CONVERSATION }
            FleetRecentConversation(id, agent.agentId, agent.name, title, "", time, time.toString())
        }
    }
    val chats = current()
    SideEffect { if (chats.isNotEmpty()) shown.value = chats }
    val expanded = remember { mutableStateOf(false) }
    if (expanded.value) {
        page.options.runningPane({ expanded.value = false }) {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                chats.ifEmpty { shown.value }.forEach { chat ->
                    RecentRow(chat, page, beforeOpen = { expanded.value = false }, tag = "running-${chat.conversationId}")
                }
            }
        }
    }
    return {
        runningTap(RunningChats(current(), shown.value), agents.first().agentId, page.navigation) { expanded.value = true }
    }
}
