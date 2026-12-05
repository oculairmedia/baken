package com.letta.mobile.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.letta.mobile.ui.components.foundation.LettaMenuEntry
import com.letta.mobile.ui.components.foundation.LettaMenuItem
import com.letta.mobile.ui.host.LettaMenu
import com.letta.mobile.ui.theme.LettaDimens

/**
 * The app's small action menu (the plus buttons, the agent kebab, row overflow): a list of
 * [LettaMenuItem]s in the host's menu container ([LettaMenu]), anchored to whatever it is composed
 * inside. Every row is the shared menu row, so every menu looks the same and a design change is one
 * edit; a menu that needs dividers or a status line among its rows composes those rows inside
 * [LettaMenu] itself, with the same row (LettaMenuEntry).
 *
 * A chosen item runs just after the menu closes, on a scope that does not belong to the menu (see
 * [com.letta.mobile.ui.components.foundation.LocalMenuActionScope]).
 */
@Composable
fun LettaPopupMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    items: List<LettaMenuItem>,
    modifier: Modifier = Modifier,
) {
    LettaMenu(expanded = expanded, onDismiss = onDismiss, modifier = modifier) {
        items.forEach { item -> LettaMenuEntry(item, onDismiss) }
    }
}

/**
 * A small read-only card anchored to whatever it is composed inside: a [title] over label/value
 * rows ([LettaToolCardFacts]) in the host's menu container, so it opens, closes and dismisses on an
 * outside tap like every menu. For a glance at something's figures, not for actions.
 */
@Composable
internal fun LettaFactsPopover(expanded: Boolean, onDismiss: () -> Unit, title: String, facts: List<LettaToolCardFact>) {
    LettaMenu(expanded = expanded, onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .widthIn(max = LettaDimens.Pane.sidePanelWidth)
                .padding(horizontal = LettaDimens.Space.lg, vertical = LettaDimens.Space.sm)
                .testTag(LETTA_FACTS_POPOVER_TAG),
            verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            LettaToolCardFacts(facts)
        }
    }
}

/** The tag on a [LettaFactsPopover]'s content, whichever container drew it. */
internal const val LETTA_FACTS_POPOVER_TAG = "letta_facts_popover"
