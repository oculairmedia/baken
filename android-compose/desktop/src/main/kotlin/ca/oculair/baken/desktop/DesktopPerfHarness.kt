package ca.oculair.baken.desktop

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
import ca.oculair.baken.ui.perf.PerfTargets
import ca.oculair.baken.ui.perf.PerfTranscript
import ca.oculair.baken.ui.perf.UnattendedPerfRun

@Composable
internal fun DesktopPerfHarness(context: DesktopShellContext, content: @Composable (Modifier) -> Unit) {
    val current = rememberUpdatedState(context) // the shell replaces its services while the session runs
    val perfRun = remember { UnattendedPerfRun.fromSystemProperty() }
    val mascotRegistry = LocalMascotRegistry.current
    LaunchedEffect(perfRun) {
        if (perfRun.diagnostic) {
            val agent = PerfTranscript.AGENT_ID
            mascotRegistry.update(mapOf(agent to MascotIdentity.seeded(agent)))
        }
        perfRun.runIfRequested(PerfTargets({ c, m -> current.value.core.chatController.presentLocalTranscript(c, m) },
            { current.value.navigator.navigate(it) }, { current.value.shell.nucleusApplicationScope.exitApplication() },
            { current.value.core.chatController.presentPerfWorkingTurn() }))
    }
    CompositionLocalProvider(
        LocalTimelineListProbe provides perfRun.timelineProbe,
        LocalDrawAttributionOff provides perfRun.disabledDrawCandidates,
    ) { content(perfRun.drawProbe) }
}
