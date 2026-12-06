package com.letta.mobile.ui.shell.sidebar

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import com.letta.mobile.sharedui.resources.Res
import com.letta.mobile.sharedui.resources.shell_app_page_back
import com.letta.mobile.sharedui.resources.shell_app_page_back_to
import com.letta.mobile.ui.components.row.LettaListRow
import com.letta.mobile.ui.components.row.LettaListRowSpec
import com.letta.mobile.ui.icons.LettaIcons
import com.letta.mobile.ui.theme.LettaDimens
import org.jetbrains.compose.resources.stringResource

/** Test tags for the column an app-wide page shows in place of the agent panel. */
internal object ShellAppPageColumnTags {
    const val COLUMN = "shell-app-page-column"
    const val BACK = "shell-app-page-back"
}

/**
 * The column an app-wide page shows where the agent panel sits: one "Back to <agent>" row that
 * returns to the page the agent last showed. The agent's sections, chats and New chat stay off it,
 * so the window carries one navigation column beside the rail; the page draws its own sections.
 * [agentName] blank (no focused agent) reads plain "Back". [modifier] sizes and paints it.
 */
@Composable
internal fun ShellAppPageColumn(agentName: String, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val label = if (agentName.isBlank()) {
        stringResource(Res.string.shell_app_page_back)
    } else {
        stringResource(Res.string.shell_app_page_back_to, agentName)
    }
    Column(
        modifier = modifier
            .testTag(ShellAppPageColumnTags.COLUMN)
            .padding(horizontal = LettaDimens.Space.lg, vertical = LettaDimens.Space.lg),
        verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.hair),
    ) {
        LettaListRow(
            spec = LettaListRowSpec(title = label, icon = LettaIcons.ArrowBack, role = Role.Button),
            onClick = onBack,
            modifier = Modifier.testTag(ShellAppPageColumnTags.BACK),
        )
    }
}
