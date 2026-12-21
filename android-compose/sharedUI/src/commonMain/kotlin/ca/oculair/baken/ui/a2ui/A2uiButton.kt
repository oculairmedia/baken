package ca.oculair.baken.ui.a2ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import ca.oculair.baken.data.a2ui.A2uiComponent
import ca.oculair.baken.data.timeline.timelineLogger
import ca.oculair.baken.ui.components.foundation.LettaSpinner
import ca.oculair.baken.ui.theme.LettaDimens
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.delay

private val a2uiLog by lazy { timelineLogger("A2UI") }

@Composable
internal fun A2uiRenderContext.A2uiButton(
    component: A2uiComponent,
    modifier: Modifier = Modifier,
) {
    val label = component.resolveButtonLabel(surface, renderScope)
    val action = component.action(surface, renderScope)
    val localOpenUrl = component.localOpenUrl(surface, renderScope)
    val openLink = rememberA2uiLinkOpener()
    val haptic = LocalHapticFeedback.current
    var inFlight by remember(surface.surfaceId, component.id) { mutableStateOf(false) }

    TrackSubmission(inFlight) { inFlight = false }

    val actionable = action != null || localOpenUrl != null
    val ready = label != null && actionable
    Button(
        onClick = {
            if (inFlight) return@Button
            if (localOpenUrl != null) {
                a2uiLog.debug(
                    "Button onClick: opening URL surfaceId=${surface.surfaceId} " +
                        "componentId=${component.id} action=open_url",
                )
                A2uiHaptics.confirm(haptic)
                openLink(localOpenUrl) // letta-mobile-by4vm.3: host link policy, confirm by default
                return@Button
            }
            dispatchButton(component) {
                A2uiHaptics.confirm(haptic)
                inFlight = true
            }
        },
        enabled = ready && !inFlight,
        modifier = modifier,
    ) {
        ButtonLabel(label, inFlight)
    }
}

@Composable
private fun ButtonLabel(label: String?, inFlight: Boolean) {
    if (label == null) {
        A2uiSkeletonLine(
            modifier = Modifier
                .widthIn(min = A2uiDimens.keyColumnWidth)
                .testTag(A2uiTestTags.MISSING_TEXT),
            height = LettaDimens.Space.md,
        )
    } else {
        Row(
            horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (inFlight) {
                LettaSpinner(Modifier.testTag(A2uiTestTags.BUTTON_PROGRESS))
            }
            Text(
                text = label,
                color = if (inFlight) {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f)
                } else {
                    Color.Unspecified
                },
            )
        }
    }
}

private fun A2uiRenderContext.dispatchButton(component: A2uiComponent, begin: () -> Unit) {
    val resolved = component.action(surface, renderScope)
    if (resolved == null) {
        a2uiLog.warn(
            "Button onClick: action unresolved surfaceId=${surface.surfaceId} " +
                "componentId=${component.id}",
        )
    } else {
        a2uiLog.debug(
            "Button onClick: dispatching surfaceId=${surface.surfaceId} " +
                "componentId=${component.id} event=${resolved.name}",
        )
        begin()
        onPendingActionDelta(1)
        onAction(resolved)
    }
}

@Composable
private fun A2uiRenderContext.TrackSubmission(inFlight: Boolean, finish: () -> Unit) {
    LaunchedEffect(inFlight) {
        if (!inFlight) return@LaunchedEffect
        delay(A2uiButtonLocalTimeoutMillis.milliseconds)
        finish()
        onPendingActionDelta(-1)
    }

    LaunchedEffect(actionResolutionToken) {
        if (actionResolutionToken > 0 && inFlight) {
            finish()
            onPendingActionDelta(-1)
        }
    }
}
