package ca.oculair.baken.ui.chat

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.semantics.contentDescription
import ca.oculair.baken.ui.chat.placement.ChatExecution
import ca.oculair.baken.ui.components.foundation.LettaStatusDot
import ca.oculair.baken.data.node.placement.ReplicationIndicator
import ca.oculair.baken.ui.shell.placement.tone
import ca.oculair.baken.sharedui.resources.agent_host_online
import ca.oculair.baken.sharedui.resources.agent_host_offline
import ca.oculair.baken.sharedui.resources.agent_host_moving
import ca.oculair.baken.sharedui.resources.agent_host_behind
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.chat_surface_canvas_switch_agent
import ca.oculair.baken.ui.icons.LettaIcons
import ca.oculair.baken.ui.mascot.AgentAvatar
import ca.oculair.baken.ui.mascot.mascotAtWork
import ca.oculair.baken.ui.theme.LettaDimens
import org.jetbrains.compose.resources.stringResource

internal object AgentIdentityPillTestTags {
    /** The pill's surface: one per screen, wherever it is drawn. */
    const val HOST_LINE = "agent-identity-host"
    const val PILL = "agent_identity_pill"

    /** The tappable identity row inside it (tap: switch agents; long press: pin). */
    const val TRIGGER = "agent_identity_pill_trigger"
}

/**
 * The chat header's black pill: the shape, colours, padding and type style every agent pill
 * shares. It sets its own text style rather than inheriting one, so it looks the same in an app
 * bar's title slot (which would hand it titleLarge) and floating on its own (which would not).
 * The header also draws its search field inside it.
 */
@Composable
fun AgentPillSurface(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    PillSurface(modifier, compact = false, content)
}

@Composable
private fun PillSurface(modifier: Modifier, compact: Boolean, content: @Composable () -> Unit) {
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = Color.Black,
        contentColor = Color.White,
    ) {
        ProvideTextStyle(MaterialTheme.typography.titleLarge) {
            val vertical = if (compact) LettaDimens.Space.hair else LettaDimens.Space.md
            Box(Modifier.padding(horizontal = LettaDimens.Space.lg, vertical = vertical)) {
                content()
            }
        }
    }
}

/** What [AgentIdentityPill] shows and does: tap switches agents, long press pins. */
data class AgentIdentity(
    val agentId: String,
    val name: String,
    val isFavorite: Boolean,
    val isPinned: Boolean,
    val onClick: () -> Unit,
    val onLongClick: () -> Unit,
)

/**
 * The agent at a glance - avatar, name and favourite mark in [AgentPillSurface]. The phone canvas
 * mode also keeps this pill where the header was; tap and long-press actions stay available.
 */
@Composable
fun AgentIdentityPill(identity: AgentIdentity, modifier: Modifier = Modifier) {
    AgentIdentityPill(identity, null, modifier)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun AgentIdentityPill(identity: AgentIdentity, placement: ChatExecution?, modifier: Modifier = Modifier) {
    val agentId = identity.agentId
    val name = identity.name
    val switchAgentLabel = stringResource(Res.string.chat_surface_canvas_switch_agent)
    PillSurface(modifier.testTag(AgentIdentityPillTestTags.PILL), compact = placement != null) {
        Row(
            modifier = Modifier
                .testTag(AgentIdentityPillTestTags.TRIGGER)
                .semantics { stateDescription = if (identity.isPinned) "Pinned" else "Not pinned" }
                .combinedClickable(
                    role = Role.Button,
                    onClickLabel = switchAgentLabel,
                    onClick = identity.onClick,
                    onLongClick = identity.onLongClick,
                )
                .padding(end = LettaDimens.Space.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs),
        ) {
            // The agent's avatar as a chip before its name (letta-mobile-8jtf3). Alive while the
            // agent is idle; the moment a run starts it turns into a still and the composer
            // companion carries the motion - one moving character per screen.
            AgentAvatar(
                agentId = agentId,
                name = name,
                size = AvatarSize,
                modifier = Modifier.padding(end = LettaDimens.Space.xs),
                live = !mascotAtWork(agentId),
            )
            Column(Modifier.weight(1f, fill = false)) {
                Text(
                    text = name,
                    style = if (placement == null) MaterialTheme.typography.titleLarge else MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (placement != null) ConfirmedChatHost(placement)
            }
            if (identity.isFavorite) {
                Icon(
                    LettaIcons.Star,
                    contentDescription = "Favorite agent",
                    modifier = Modifier.size(MarkSize),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

@Composable
private fun ConfirmedChatHost(shown: ChatExecution) {
    val host = shown.host ?: return
    val indicator = shown.indicator ?: return
    Row(Modifier.testTag(AgentIdentityPillTestTags.HOST_LINE), verticalAlignment = Alignment.CenterVertically) {
        val status = when (indicator) {
            is ReplicationIndicator.Behind -> stringResource(Res.string.agent_host_behind, indicator.entries)
            ReplicationIndicator.Moving -> stringResource(Res.string.agent_host_moving)
            is ReplicationIndicator.HolderOffline, ReplicationIndicator.NoHolder -> stringResource(Res.string.agent_host_offline)
            ReplicationIndicator.CaughtUp, ReplicationIndicator.RemoteHolder, ReplicationIndicator.HeldHere ->
                stringResource(Res.string.agent_host_online)
        }
        LettaStatusDot(indicator.tone(), Modifier.semantics { contentDescription = status })
        Text(
            host,
            modifier = Modifier.padding(start = LettaDimens.Space.xs),
            style = MaterialTheme.typography.labelSmall,
            color = Color.LightGray,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private val AvatarSize = LettaDimens.Space.xxl
private val MarkSize = LettaDimens.Space.lg
