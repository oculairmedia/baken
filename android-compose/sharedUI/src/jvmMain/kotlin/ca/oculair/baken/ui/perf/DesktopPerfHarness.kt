package ca.oculair.baken.ui.perf

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import ca.oculair.baken.avatar.core.model.MascotIdentity
import ca.oculair.baken.ui.chat.surface.timeline.LocalTimelineListProbe
import ca.oculair.baken.ui.diagnostics.LocalDrawAttributionOff
import ca.oculair.baken.ui.mascot.LocalMascotRegistry

@Composable
fun DesktopPerfHarness(targets: PerfTargets, content: @Composable (Modifier) -> Unit) {
    val current = rememberUpdatedState(targets)
    val perfRun = remember { UnattendedPerfRun.fromSystemProperty() }
    val mascotRegistry = LocalMascotRegistry.current
    LaunchedEffect(perfRun) {
        if (perfRun.diagnostic) {
            val agent = PerfTranscript.AGENT_ID
            mascotRegistry.update(mapOf(agent to MascotIdentity.seeded(agent)))
        }
        perfRun.runIfRequested(PerfTargets(
            { conversation, messages -> current.value.presentTranscript(conversation, messages) },
            { current.value.navigate(it) }, { current.value.exit() }, { current.value.setWorking() },
        ))
    }
    CompositionLocalProvider(
        LocalTimelineListProbe provides perfRun.timelineProbe,
        LocalDrawAttributionOff provides perfRun.disabledDrawCandidates,
    ) { content(perfRun.drawProbe) }
}
