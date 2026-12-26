package ca.oculair.baken.ui.memory

import androidx.compose.ui.platform.testTag
import ca.oculair.baken.ui.components.foundation.LettaChipTabRow
import ca.oculair.baken.ui.components.foundation.LettaChipTab
import ca.oculair.baken.ui.components.LettaRefreshAction
import ca.oculair.baken.ui.components.foundation.LettaMenuItem
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import ca.oculair.baken.data.memory.MemoryParityAgentOption
import ca.oculair.baken.data.memory.MemoryParityControllerState
import ca.oculair.baken.data.memory.graph.MemoryPageActions
import ca.oculair.baken.ui.components.disclosure.ChevronEmphasis
import ca.oculair.baken.ui.components.LettaInlineError
import ca.oculair.baken.ui.components.LettaPageHeader
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.components.disclosure.LettaMenuIndicator
import ca.oculair.baken.ui.components.disclosure.LettaMenuIndicatorStyle
import ca.oculair.baken.ui.components.LettaPopupMenu

/** The host's presentation choices, and [canCreateBlock]: offer "New block". */
internal data class MemoryChromeOptions(val page: MemoryPageOptions, val canCreateBlock: Boolean)

/**
 * The shared page header (title, a standalone page's agent picker, refresh, "New block", the host's controls) with the
 * load error and the context window meter under it, above the graph. The counts are not repeated
 * here: the graph's legend chips carry them. The chrome scrolls (with nothing to scroll) so a pull
 * on it reaches the page's LettaRefreshable on touch; the graph keeps its drags for panning.
 */
@Composable
internal fun MemoryPageChrome(
    parity: MemoryParityControllerState,
    actions: MemoryPageActions,
    options: MemoryChromeOptions,
    modifier: Modifier = Modifier,
) {
    val picker: (@Composable () -> Unit)? = if (parity.agents.isNotEmpty()) {
        { MemoryAgentPicker(parity.agents, parity.memory.selectedAgentId, actions::selectAgent) }
    } else {
        null
    }
    LettaPageHeader(
        title = "Memory".takeIf { options.page.showTitle },
        modifier = modifier.verticalScroll(rememberScrollState()),
        primaryAction = LettaMenuItem(label = "New block", onClick = actions::beginCreate).takeIf { options.canCreateBlock },
        context = options.page.headerContext ?: picker,
        // Touch pulls the chrome down instead (MemoryPage's LettaRefreshable).
        refresh = { LettaRefreshAction(refreshing = parity.isLoading, onRefresh = actions::refresh) },
        controls = {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                options.page.headerControls?.let { controls -> Box { controls() } }
                MemoryContextMeter(
                    parity.memory.summary,
                    Modifier.widthIn(max = LettaDimens.Pane.sidePanelWidth).width(CONTEXT_WIDTH).testTag(MEMORY_CONTEXT_BAR_TAG),
                )
            }
        },
    ) {
        parity.errorMessage?.let { MemoryErrorBanner(it) }
    }
}

/**
 * The agent whose memory the page shows: the header's context control on a standalone page. The
 * Memory destination has none; the shell's rail, panel or phone header picks its agent.
 */
@Composable
private fun MemoryAgentPicker(
    agents: List<MemoryParityAgentOption>,
    selectedAgentId: String?,
    onAgentSelected: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val selected = agents.firstOrNull { it.id == selectedAgentId }
    Box {
        OutlinedButton(
            onClick = { expanded = true },
            modifier = Modifier.widthIn(max = LettaDimens.Pane.sidePanelWidth).testTag(MEMORY_AGENT_PICKER_TAG),
        ) {
            Text(
                selected?.name ?: CHOOSE_AGENT,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            LettaMenuIndicator(
                contentDescription = CHOOSE_AGENT,
                style = LettaMenuIndicatorStyle(emphasis = ChevronEmphasis.Emphasized, compact = false),
            )
        }
        LettaPopupMenu(
            expanded = expanded,
            onDismiss = { expanded = false },
            items = agents.map { agent -> LettaMenuItem(agent.name) { onAgentSelected(agent.id) } },
        )
    }
}

private const val CHOOSE_AGENT = "Choose agent"

/** Test tag of the agent picker a standalone [MemoryPage] draws when its host does not pick the agent. */
internal const val MEMORY_AGENT_PICKER_TAG = "memory_agent_picker"

/** Test tag of the context window meter under the header's controls row. */
internal const val MEMORY_CONTEXT_BAR_TAG = "memory_context_bar"
private val CONTEXT_WIDTH = androidx.compose.ui.unit.Dp(268f)

@Composable
internal fun MemoryViewControls(switch: @Composable () -> Unit, action: @Composable () -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm)) {
        Box(Modifier.weight(1f, fill = false)) { switch() }
        action()
    }
}

/**  (S13): the page's load failure, as every page shows one. */
@Composable
private fun MemoryErrorBanner(message: String) {
    LettaInlineError(message = message, title = null)
}

/**
 * The Memory destination's view switch (Blocks | Files) for the header's controls row: one chip per
 * [labels] entry, tagged by [tags], the [selected] one raised.
 */
@Composable
internal fun MemoryViewSwitch(labels: List<String>, tags: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    LettaChipTabRow {
        labels.forEachIndexed { index, label ->
            LettaChipTab(text = label, active = index == selected, onClick = { onSelect(index) }, modifier = Modifier.testTag(tags[index]))
        }
    }
}
