package com.letta.mobile.ui.shell.workspace

import com.letta.mobile.data.shell.ShellDestination
import com.letta.mobile.data.shell.ShellPageKind

/**
 * The pages about the whole app rather than the focused agent: the window's settings, the provider
 * accounts, every agent's runs, the starter templates, the projects and the plugins. On these the
 * wide window's agent panel gives way to the "Back to <agent>" column.
 */
internal val AppWidePageKinds: Set<ShellPageKind> = setOf(
    ShellPageKind.Settings,
    ShellPageKind.Providers,
    ShellPageKind.Runs,
    ShellPageKind.Templates,
    ShellPageKind.Projects,
    ShellPageKind.Plugins,
)

/** Whether this page is about the whole app, so the agent panel steps aside for it. */
internal val ShellDestination.isAppWidePage: Boolean get() = kind in AppWidePageKinds

/** Whether this page is one of the focused agent's own: not app-wide, not Home or the diagnostics overview. */
internal val ShellDestination.isAgentPage: Boolean
    get() = !isAppWidePage && kind != ShellPageKind.Home && kind != ShellPageKind.Overview
