package ca.oculair.baken.ui.shell.pages.home

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.unit.Dp
import ca.oculair.baken.data.home.greeting.GreetingBehavior
import ca.oculair.baken.data.home.greeting.GreetingState
import ca.oculair.baken.data.home.greeting.GreetingTarget
import ca.oculair.baken.ui.shell.tokens.ShellDimens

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
