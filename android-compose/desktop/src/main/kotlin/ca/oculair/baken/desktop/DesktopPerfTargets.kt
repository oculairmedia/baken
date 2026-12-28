package ca.oculair.baken.desktop

import ca.oculair.baken.ui.perf.PerfTargets

internal fun desktopPerfTargets(context: DesktopShellContext) = PerfTargets(
    { conversation, messages -> context.core.chatController.presentLocalTranscript(conversation, messages) },
    { context.navigator.navigate(it) },
    { context.shell.nucleusApplicationScope.exitApplication() },
    { context.core.chatController.presentPerfWorkingTurn() },
)
