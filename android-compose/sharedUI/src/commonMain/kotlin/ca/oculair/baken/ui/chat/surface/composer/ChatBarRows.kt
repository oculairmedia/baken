package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.composer_host_connecting
import ca.oculair.baken.sharedui.resources.composer_host_offline
import ca.oculair.baken.sharedui.resources.composer_host_online
import ca.oculair.baken.ui.theme.tokens.LettaStatusTone
import ca.oculair.baken.sharedui.resources.composer_run_on
import ca.oculair.baken.sharedui.resources.composer_run_on_busy
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.session.ChatSurfaceIntent
import ca.oculair.baken.ui.chat.surface.touchStyle
import ca.oculair.baken.ui.components.foundation.LettaStatusDot
import ca.oculair.baken.ui.context.ModelPickerHost
import ca.oculair.baken.ui.icons.LettaIcons
import ca.oculair.baken.ui.shell.placement.LocalShellAgentReplication
import ca.oculair.baken.ui.shell.placement.tone
import ca.oculair.baken.ui.shell.sidebar.LocalExecutionToggle
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.TouchComposerDimens
import org.jetbrains.compose.resources.stringResource

/** Keep the same field (and IME session) in both layouts. Only its neighbours move. */
@Composable
internal fun ChatBarRows(
    model: ComposerModel,
    style: ComposerFieldStyle,
    plus: @Composable () -> Unit,
    trailing: @Composable () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val expanded = focused || model.composer.text.isNotEmpty() || model.composer.hasPayload
    // Align a multiline draft to the inset of the controls on the row below.
    val fieldPadding = if (expanded) TouchComposerDimens.actionTarget else TouchComposerDimens.fieldPadding
    val leading = @Composable {
        if (model.offersOpenCanvas && !touchStyle()) {
            ComposerShowCanvasButton(onShowCanvas = { model.onIntent(ChatSurfaceIntent.OpenCanvas) })
        }
        plus()
    }
    Column(Modifier.fillMaxWidth().onFocusChanged { if (!it.hasFocus) focused = false }.focusGroup()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (!expanded) leading()
            Box(Modifier.weight(1f).padding(horizontal = fieldPadding, vertical = LettaDimens.Space.sm)) {
                ComposerTextField(
                    model,
                    style.copy(imeSend = touchStyle()),
                    Modifier.onFocusChanged { if (it.isFocused) focused = true },
                )
            }
            if (!expanded) trailing()
        }
        if (expanded) {
            Row(Modifier.fillMaxWidth().testTag(ComposerTestTags.CONTROLS), verticalAlignment = Alignment.CenterVertically) {
                leading()
                Box(Modifier.weight(1f)) { AgentControl(model) }
                model.composer.permissionMode?.let { ComposerPermissionModeLine(it, model.actions::setPermissionMode, compact = true) }
                trailing()
            }
        }
        model.host.modelPicker?.let { picker ->
            ModelPickerHost(
                picker,
                selectedValue = model.composer.model?.currentHandle,
                effort = composerEffortSection(model.composer.model, model.actions),
            )
        }
    }
}

@Composable
private fun AgentControl(model: ComposerModel) {
    val current = model.composer.model
    val usage = model.composer.contextUsage
    if (current != null && model.showModel) {
        ComposerModelControl(current, model.host, context = usage, supporting = { ConfirmedChatHost() })
    } else {
        Column {
            val name = model.uiState.agentName
            if (name.isNotBlank()) Text(name, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            usage?.let { ComposerContextIndicator(it, compact = true) }
            ConfirmedChatHost()
        }
    }
}

@Composable
private fun ConfirmedChatHost() {
    val shown = LocalShellAgentReplication.current ?: return
    val host = shown.confirmedHostName ?: return
    val tone = shown.replication.indicator.tone()
    Row(verticalAlignment = Alignment.CenterVertically) {
        val status = stringResource(
            when (tone) {
                LettaStatusTone.Success -> Res.string.composer_host_online
                LettaStatusTone.Idle -> Res.string.composer_host_offline
                else -> Res.string.composer_host_connecting
            },
        )
        LettaStatusDot(tone, Modifier.semantics { contentDescription = status })
        Text(
            host,
            modifier = Modifier.padding(start = LettaDimens.Space.xs),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun executionSheetItem(state: ChatUiState): TouchSheetItem? {
    val execution = LocalExecutionToggle.current ?: return null
    val busy = state.isRunInFlight || state.runPhase?.isBusy == true
    return TouchSheetItem(
        label = stringResource(Res.string.composer_run_on),
        icon = LettaIcons.Server,
        onClick = { if (!busy && !execution.shown) execution.toggle() },
        enabled = !busy,
        reason = if (busy) stringResource(Res.string.composer_run_on_busy) else null,
    )
}
