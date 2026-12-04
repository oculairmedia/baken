package com.letta.mobile.data.shell

import kotlinx.coroutines.delay
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * A scripted walk through every top-level shell page, for runs nobody drives by hand: re-tracing a
 * GraalVM native image's reachability metadata under the tracing agent, and smoke launches. It is
 * off unless the launch sets [PROPERTY] to the dwell per page in milliseconds. Every page kind is
 * visited (the `when` below makes a new kind a compile error until it is placed), Skills in both
 * sections and Settings at every section, each opened through its `meridian://` link so the walk
 * takes the same route a deep link does.
 */
object ShellRouteWalk {
    const val PROPERTY: String = "letta.desktop.routeWalk"

    /** The dwell [PROPERTY] asks for, or null when the walk is off (unset, unparsable or not positive). */
    fun requestedDwell(value: String? = System.getProperty(PROPERTY)): Duration? =
        value?.trim()?.toLongOrNull()?.takeIf { it > 0L }?.milliseconds

    fun destinations(): List<ShellDestination> = ShellPageKind.entries.flatMap { kind ->
        when (kind) {
            ShellPageKind.Home -> listOf(ShellDestination.Home)
            ShellPageKind.Chat -> listOf(ShellDestination.Chat())
            ShellPageKind.Canvas -> listOf(ShellDestination.Canvas())
            ShellPageKind.Memory -> listOf(ShellDestination.Memory())
            ShellPageKind.Schedules -> listOf(ShellDestination.Schedules())
            ShellPageKind.Channels -> listOf(ShellDestination.Channels)
            ShellPageKind.Skills -> ShellSkillsSection.entries.map { ShellDestination.Skills(section = it) }
            ShellPageKind.Settings -> listOf(ShellDestination.Settings()) +
                ShellSettingsSection.entries.map { ShellDestination.Settings(it) }
            ShellPageKind.AgentEditor -> listOf(ShellDestination.AgentEditor())
            ShellPageKind.Providers -> listOf(ShellDestination.Providers)
            ShellPageKind.Overview -> listOf(ShellDestination.Overview)
            ShellPageKind.Runs -> listOf(ShellDestination.Runs)
            ShellPageKind.Templates -> listOf(ShellDestination.Templates)
            ShellPageKind.Projects -> listOf(ShellDestination.Projects)
            ShellPageKind.Plugins -> listOf(ShellDestination.Plugins)
        }
    }

    /** Opens each page's link with [open], holding each for [dwell] so it loads and draws. */
    suspend fun walk(dwell: Duration, open: (link: String) -> Unit) {
        destinations().forEach { destination ->
            open(ShellDeepLink.linkTo(destination))
            delay(dwell)
        }
    }
}
