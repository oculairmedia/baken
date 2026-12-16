package com.letta.mobile.ui.shell.pages.home

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.unit.Dp
import com.letta.mobile.data.home.greeting.GreetingBehavior
import com.letta.mobile.data.home.greeting.GreetingState
import com.letta.mobile.data.home.greeting.GreetingTarget
import com.letta.mobile.ui.shell.tokens.ShellDimens

internal val LocalPlazaLive = compositionLocalOf<Set<String>?> { null }

// Keep the crowd visible without asking every Rive scene for pixels on every frame.
internal fun plazaLiveCount(width: Dp) = (width / ShellDimens.homeLineupLarge).toInt().coerceIn(3, 8)

internal fun GreetingState.plazaLiveIds(limit: Int): Set<String> {
    if (reducedMotion) return emptySet()
    return actors.sortedByDescending { actor ->
        when {
            pointer == GreetingTarget.Actor(actor.id) -> 4
            actor.gesture != null -> 3
            actor.mood.busy -> 2
            actor.behavior != GreetingBehavior.SETTLED -> 1
            else -> 0
        }
    }.take(limit).mapTo(linkedSetOf()) { it.id }
}
