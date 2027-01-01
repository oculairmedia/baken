package ca.oculair.baken.ui.settings

import ca.oculair.baken.ui.scroll.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import ca.oculair.baken.data.settings.SettingsGroup
import ca.oculair.baken.ui.components.foundation.LettaChipTab
import ca.oculair.baken.ui.icons.LettaIcons
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.tokens.LettaTextStyles
import ca.oculair.baken.ui.components.foundation.LettaSearchOptions
import ca.oculair.baken.ui.components.foundation.LettaSearchField
import ca.oculair.baken.ui.components.foundation.LettaSectionRail
import ca.oculair.baken.ui.components.foundation.LettaSectionTab
import ca.oculair.baken.ui.components.foundation.LettaSectionTabSpec

/**
 * The Settings page's three form factors. [Phone]: one scrolling list with
 * the search under the title. [Medium]: the same list under a sticky row of section chips. [Wide]: a
 * section rail (search on top, scroll-spy selection) beside a content column capped at a readable width.
 */
internal enum class SettingsLayout(
    /** The content column's side gutter. */
    val gutter: Dp,
    /** The content column's widest; a phone uses its whole width. */
    val columnMaxWidth: Dp,
) {
    Phone(LettaDimens.Space.lg, Dp.Unspecified),
    Medium(LettaDimens.Space.xl, LettaDimens.Pane.settingsColumnMaxWidth),
    Wide(LettaDimens.Space.xl, LettaDimens.Pane.settingsColumnMaxWidth),
    ;

    companion object {
        fun of(width: Dp): SettingsLayout = when {
            width >= LettaDimens.Pane.settingsWideBreakpoint -> Wide
            width >= LettaDimens.Pane.settingsMediumBreakpoint -> Medium
            else -> Phone
        }
    }
}

/**
 * The group the reader is in: the last one whose top has scrolled within [slop] of the top, or the
 * last group once the page is scrolled to its end (a short last group never reaches the top).
 * [anchors] are each group's top in the scrolling column, in page order.
 */
internal fun settingsScrollSpy(anchors: List<Pair<SettingsGroup, Int>>, scroll: Int, atEnd: Boolean, slop: Int): SettingsGroup? {
    if (anchors.isEmpty()) return null
    if (atEnd && scroll > 0) return anchors.last().first
    return anchors.lastOrNull { (_, top) -> top <= scroll + slop }?.first ?: anchors.first().first
}

/** A group's glyph in the section rail. */
internal val SettingsGroup.icon: ImageVector
    get() = when (this) {
        SettingsGroup.Backend -> LettaIcons.Server
        SettingsGroup.Chat -> LettaIcons.Chat
        SettingsGroup.Appearance -> LettaIcons.AutoAwesome
        SettingsGroup.Notifications -> LettaIcons.Lightbulb
        SettingsGroup.Providers -> LettaIcons.Key
        SettingsGroup.About -> LettaIcons.Info
        SettingsGroup.Developer -> LettaIcons.Code
        SettingsGroup.Danger -> LettaIcons.Warning
    }

/** The search field: under the title on a phone, on top of the rail on a wide window. */
@Composable
internal fun SettingsSearchField(query: String, onQueryChange: (String) -> Unit, modifier: Modifier = Modifier) {
    LettaSearchField(
        query = query,
        onQueryChange = onQueryChange,
        modifier = modifier.fillMaxWidth().testTag(SettingsPageTags.SEARCH),
        options = LettaSearchOptions(placeholder = SettingsCopy.SEARCH),
    )
}

/** The section rail of a wide window: one tab per group, the one in view selected. */
@Composable
internal fun SettingsRail(groups: List<SettingsGroup>, active: SettingsGroup?,
    onOpen: (SettingsGroup) -> Unit, modifier: Modifier = Modifier) {
    LettaSectionRail(modifier.testTag(SettingsPageTags.RAIL)) {
        groups.forEach { group ->
            LettaSectionTab(
                spec = LettaSectionTabSpec(group.title, group.icon, destructive = group == SettingsGroup.Danger),
                selected = group == active,
                onClick = { onOpen(group) },
                modifier = Modifier.testTag(SettingsPageTags.RAIL_PREFIX + group.name),
            )
        }
    }
}

/** The sticky chip row of a medium window: one chip per group, the one in view raised. */
@Composable
internal fun SettingsChips(groups: List<SettingsGroup>, active: SettingsGroup?,
    onOpen: (SettingsGroup) -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).selectableGroup().testTag(SettingsPageTags.CHIPS),
        horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
    ) {
        groups.forEach { group ->
            LettaChipTab(
                text = group.title,
                active = group == active,
                onClick = { onOpen(group) },
                modifier = Modifier.testTag(SettingsPageTags.CHIP_PREFIX + group.name),
            )
        }
    }
}

/** A group's small header over its cards; the danger zone's reads red. */
@Composable
internal fun SettingsGroupHeader(group: SettingsGroup) {
    Text(
        group.title,
        style = LettaTextStyles.labelSemibold,
        color = if (group == SettingsGroup.Danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = LettaDimens.Space.xs, top = LettaDimens.Space.sm),
    )
}
