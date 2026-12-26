package ca.oculair.baken.ui.pairing.journey

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import ca.oculair.baken.data.pairing.journey.approve.JoinAccessChoice
import ca.oculair.baken.data.pairing.journey.approve.JoinRequestCard
import ca.oculair.baken.ui.components.choice.LettaSegment
import ca.oculair.baken.ui.components.choice.LettaSegmentedChoice
import ca.oculair.baken.ui.components.choice.LettaSegmentedControl
import ca.oculair.baken.ui.components.foundation.LettaSpinner
import ca.oculair.baken.ui.pairing.AgentChoice
import ca.oculair.baken.ui.pairing.AgentScopePicker
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.tokens.LettaSurfaceSizes
import ca.oculair.baken.ui.theme.tokens.LettaTextStyles

/**
 * The card a device that already has access shows, unprompted, when another one wants to join: the same six digits
 * as the new device, the access to give it (Everything by default), Not me and Approve. Then the outcome.
 */
@Composable
internal fun JoinRequestCardView(
    card: JoinRequestCard,
    agents: List<AgentChoice>,
    actions: JoinRequestActions,
    modifier: Modifier = Modifier,
) {
    if (card == JoinRequestCard.None) return
    Surface(
        modifier = modifier.widthIn(max = LettaDimens.Pane.modalWidth).fillMaxWidth().testTag(FirstOpenTags.JOIN_CARD),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shadowElevation = LettaDimens.Space.sm,
    ) {
        Column(
            Modifier.padding(LettaDimens.Space.lg).semantics { liveRegion = LiveRegionMode.Polite },
            verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.md),
        ) {
            when (card) {
                is JoinRequestCard.Asking -> Asking(card, agents, actions)
                JoinRequestCard.Working -> LettaSpinner(Modifier.align(Alignment.CenterHorizontally))
                is JoinRequestCard.Added -> Outcome(FirstOpenStrings.added(card.name), actions, seeDevices = true)
                JoinRequestCard.Dismissed -> Outcome(FirstOpenStrings.DISMISSED, actions)
                is JoinRequestCard.Failed -> Failed(card, actions)
                is JoinRequestCard.PickNeedsUpdate -> PickNeedsUpdate(card, actions)
                JoinRequestCard.None -> Unit
            }
        }
    }
}

@Composable
private fun Asking(card: JoinRequestCard.Asking, agents: List<AgentChoice>, actions: JoinRequestActions) {
    var choice by rememberSaveable { mutableStateOf(JoinAccessChoice.EVERYTHING) }
    var picked by rememberSaveable { mutableStateOf(emptySet<String>()) }
    Text(FirstOpenStrings.wantsToJoin(card.name), style = LettaTextStyles.titleMediumSemibold)
    Text(FirstOpenStrings.CHECK_PHONE, color = MaterialTheme.colorScheme.onSurfaceVariant)
    SixDigits(card.code, Modifier.testTag(FirstOpenTags.JOIN_CODE))
    LettaSegmentedControl(
        LettaSegmentedChoice(
            segments = JoinAccessChoice.entries.map { LettaSegment(it.name, FirstOpenStrings.accessLabel(it)) },
            selected = choice.name,
            showCheck = false,
            tagPrefix = FirstOpenTags.JOIN_ACCESS,
        ),
        onSelect = { key -> choice = JoinAccessChoice.valueOf(key) },
        modifier = Modifier.fillMaxWidth(),
    )
    if (choice == JoinAccessChoice.PICK_AGENTS) {
        Text(FirstOpenStrings.PICK_AGENTS_HINT, style = MaterialTheme.typography.bodySmall)
        // Bounded and scrolling, so many chosen agents never push Not me and Approve out of the card.
        Column(
            Modifier.fillMaxWidth().heightIn(max = LettaSurfaceSizes.agentPickerListMaxHeight)
                .verticalScroll(rememberScrollState()).testTag(FirstOpenTags.JOIN_AGENTS),
        ) {
            AgentScopePicker(agents, picked) { picked = it }
        }
    }
    val ready = choice != JoinAccessChoice.PICK_AGENTS || picked.isNotEmpty()
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm)) {
        // Not me first: the safe choice is never the filled button's accidental neighbour.
        FilledTonalButton(onClick = actions.onNotMe, modifier = Modifier.weight(1f).testTag(FirstOpenTags.JOIN_NOT_ME)) {
            Text(FirstOpenStrings.NOT_ME)
        }
        Button(
            onClick = { actions.onApprove(choice, picked) },
            enabled = ready,
            modifier = Modifier.weight(1f).testTag(FirstOpenTags.JOIN_APPROVE),
        ) { Text(FirstOpenStrings.APPROVE) }
    }
}

@Composable
private fun Outcome(text: String, actions: JoinRequestActions, seeDevices: Boolean = false) {
    Text(text, style = LettaTextStyles.titleSemibold)
    Row(horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm)) {
        val devices = actions.onSeeDevices?.takeIf { seeDevices }
        if (devices != null) {
            TextButton(onClick = { actions.onDone(); devices() }) { Text(FirstOpenStrings.SEE_DEVICES) }
        }
        TextButton(onClick = actions.onDone, modifier = Modifier.testTag(FirstOpenTags.JOIN_DONE)) { Text(FirstOpenStrings.DONE) }
    }
}

@Composable
private fun Failed(card: JoinRequestCard.Failed, actions: JoinRequestActions) {
    if (card.notAllowed) {
        val copy = FirstOpenStrings.NOT_ALLOWED
        Text(copy.title, style = LettaTextStyles.titleSemibold)
        Text(copy.body, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Button(onClick = actions.onDone, modifier = Modifier.testTag(FirstOpenTags.JOIN_DONE)) { Text(copy.action) }
    } else {
        Text(if (card.ended) FirstOpenStrings.REQUEST_ENDED else FirstOpenStrings.APPROVE_FAILED, style = LettaTextStyles.titleSemibold)
        TextButton(onClick = actions.onDone, modifier = Modifier.testTag(FirstOpenTags.JOIN_DONE)) { Text(FirstOpenStrings.DONE) }
    }
}

/** The Baken cannot apply a pick: nothing was confirmed; choose Everything or Chat only, or turn it away. */
@Composable
private fun PickNeedsUpdate(card: JoinRequestCard.PickNeedsUpdate, actions: JoinRequestActions) {
    Text(FirstOpenStrings.PICK_NEEDS_UPDATE, style = LettaTextStyles.titleSemibold)
    Text(FirstOpenStrings.PICK_NEEDS_UPDATE_BODY, color = MaterialTheme.colorScheme.onSurfaceVariant)
    SixDigits(card.code, Modifier.testTag(FirstOpenTags.JOIN_CODE))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm)) {
        FilledTonalButton(onClick = actions.onNotMe, modifier = Modifier.weight(1f).testTag(FirstOpenTags.JOIN_NOT_ME)) {
            Text(FirstOpenStrings.NOT_ME)
        }
        Button(onClick = actions.onChooseAgain, modifier = Modifier.weight(1f).testTag(FirstOpenTags.JOIN_CHOOSE_AGAIN)) {
            Text(FirstOpenStrings.CHOOSE_AGAIN)
        }
    }
}
