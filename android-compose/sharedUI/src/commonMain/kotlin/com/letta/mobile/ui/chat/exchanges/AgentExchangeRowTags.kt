package com.letta.mobile.ui.chat.exchanges

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import com.letta.mobile.data.chat.exchanges.AgentExchangeRound
import com.letta.mobile.data.chat.exchanges.AgentExchangeState
import com.letta.mobile.data.chat.exchanges.AgentExchangeTimelineProjection
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.ui.components.disclosure.DisclosureRow
import com.letta.mobile.ui.components.disclosure.DisclosureRowWords
import com.letta.mobile.ui.components.line.LineDisclosure
import com.letta.mobile.ui.theme.LettaDimens
import com.letta.mobile.ui.theme.tokens.LettaTextStyles

/** Stable semantics tags shared by clients' Compose tests. */
object AgentExchangeRowTags {
    private const val ROW = "agent-exchange-row-"
    private const val ROUND = "agent-exchange-round-"
    private const val REPLY = "agent-exchange-reply-"
    private const val OPEN = "agent-exchange-open-"

    fun row(exchangeId: String): String = ROW + exchangeId
    fun round(exchangeId: String, roundId: String): String = "$ROUND$exchangeId-$roundId"
    fun reply(exchangeId: String, roundId: String): String = "$REPLY$exchangeId-$roundId"
    fun open(exchangeId: String): String = OPEN + exchangeId
}

/**
 * One expandable, origin-owned exchange row. Expansion is keyed only by [AgentExchangeTimelineProjection.exchangeId],
 * so host replay updates replace the content in place without collapsing the reader's open exchange.
 */
@Composable
fun AgentExchangeRow(
    exchange: AgentExchangeTimelineProjection,
    onOpenConversation: ((agentId: String, conversationId: String) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    var expanded by remember(exchange.exchangeId) { mutableStateOf(false) }
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag(AgentExchangeRowTags.row(exchange.exchangeId)),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.padding(LettaDimens.Space.md),
            verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
        ) {
            DisclosureRow(
                disclosure = LineDisclosure(expanded = expanded, onToggle = { expanded = !expanded }),
                words = DisclosureRowWords(
                    chevronDescription = if (expanded) "Collapse agent exchange" else "Expand agent exchange",
                ),
            ) {
                ExchangeRoute(exchange.sender, exchange.recipient, exchange.state)
            }
            if (expanded) {
                exchange.rounds.forEach { round -> AgentExchangeRound(exchange.exchangeId, exchange.sender, exchange.recipient, round) }
                val destination = exchange.authorizedConversation
                if (destination != null && onOpenConversation != null) {
                    TextButton(
                        onClick = { onOpenConversation(exchange.recipient.value, destination.value) },
                        modifier = Modifier.testTag(AgentExchangeRowTags.open(exchange.exchangeId)),
                    ) {
                        Text("Open conversation")
                    }
                }
            }
        }
    }
}

@Composable
private fun AgentExchangeRound(
    exchangeId: String,
    sender: AgentId,
    recipient: AgentId,
    round: AgentExchangeRound,
) {
    Column(
        modifier = Modifier.testTag(AgentExchangeRowTags.round(exchangeId, round.roundId)),
        verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs),
    ) {
        ExchangeRoute(sender, recipient, null)
        Text(text = round.outgoingMessage, style = MaterialTheme.typography.bodyMedium)
        round.reply?.let { reply ->
            Surface(
                modifier = Modifier.testTag(AgentExchangeRowTags.reply(exchangeId, round.roundId)),
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surfaceContainer,
            ) {
                Column(
                    modifier = Modifier.padding(LettaDimens.Space.sm),
                    verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs),
                ) {
                    ExchangeRoute(reply.sender, reply.recipient, reply.state)
                    Text(reply.message, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun ExchangeRoute(sender: AgentId, recipient: AgentId, state: AgentExchangeState?) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                contentDescription = "Agent exchange from ${sender.value} to ${recipient.value}" +
                    state?.let { ", ${it.name}" }.orEmpty()
            },
        horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = sender.value,
            style = LettaTextStyles.titleSemibold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        Text("→", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            text = recipient.value,
            style = LettaTextStyles.titleSemibold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        state?.let {
            Text(
                text = it.name,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
