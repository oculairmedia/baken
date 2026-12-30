package ca.oculair.baken.ui.shell.pages.home

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import ca.oculair.baken.data.home.FleetRecentConversation
import ca.oculair.baken.ui.components.foundation.lettaClickable
import ca.oculair.baken.ui.host.LettaPane
import ca.oculair.baken.ui.host.LettaPaneKind
import ca.oculair.baken.ui.mascot.LocalMascotRegistry
import ca.oculair.baken.ui.theme.LettaDimens
import kotlin.time.Instant

@Composable
internal fun runningAction(page: HomePageScope): () -> Unit {
    val presence = LocalMascotRegistry.current.presence
    val fleet = page.state.fleet
    val chats = fleet.agents.flatMap { agent ->
        presence[agent.agentId]?.runningChats.orEmpty().map { (id, since) ->
            val time = Instant.fromEpochMilliseconds(since)
            FleetRecentConversation(id, agent.agentId, agent.name, fleet.conversationTitles[id].orEmpty(), "", time, time.toString())
        }
    }
    val expanded = remember { mutableStateOf(false) }
    val open = page.navigation.onOpenConversation
    if (expanded.value && chats.isNotEmpty()) {
        LettaPane(LettaPaneKind.Adaptive(), onDismiss = { expanded.value = false }) {
            chats.forEach { chat ->
                Column(
                    Modifier.lettaClickable(role = Role.Button, shape = MaterialTheme.shapes.small, onClick = {
                        expanded.value = false
                        open(chat)
                    }).padding(LettaDimens.Space.md),
                ) {
                    Text(chat.agentName, style = MaterialTheme.typography.titleSmall)
                    Text(chat.title)
                    Text(chat.updatedAtLabel, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
    return {
        val single = chats.singleOrNull()
        if (single != null) open(single) else expanded.value = chats.isNotEmpty()
    }
}
