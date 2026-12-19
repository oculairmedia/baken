package ca.oculair.baken.ui.shell.pages.home

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import ca.oculair.baken.data.home.greeting.GreetingMood
import ca.oculair.baken.ui.shell.pages.home.cast.CastBody
import ca.oculair.baken.ui.shell.pages.home.cast.CastRules
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.seconds

/** One outing per quiet spell. Keep the simulated homes intact so a visit never moves the crowd. */
@Composable
internal fun PlazaVisits(stage: CastStage, scene: GreetingScene, reduced: Boolean) {
    val live = LocalPlazaLive.current
    val outing = remember(stage) { mutableStateOf<Pair<String, String>?>(null) }
    DisposableEffect(stage, scene, reduced, live) {
        scene.visit = {
            if (!reduced && stage.settled && scene.canVisit()) {
                val idle = scene.state.actors.filter { it.mood == GreetingMood.IDLE && it.id in live.orEmpty() }
                val visitor = idle.randomOrNull()?.id
                if (visitor != null) {
                    val host = stage.chooseHost(visitor, idle.map { it.id } - visitor)
                    if (host != null) outing.value = visitor to host
                }
            }
            outing.value != null || !scene.canVisit()
        }
        onDispose { scene.visit = null }
    }
    val pair = outing.value ?: return
    val homes = stage.homes
    val ready = !reduced && scene.canVisit() && scene.state.actors.count {
        (it.id == pair.first || it.id == pair.second) && it.mood == GreetingMood.IDLE
    } == 2
    LaunchedEffect(pair, homes, ready, stage.dragging) {
        try {
            if (!ready || stage.dragging) return@LaunchedEffect
            val spot = stage.visitSpot(pair.first, pair.second) ?: return@LaunchedEffect
            stage.motion.retarget(homes + (pair.first to spot))
            delay(650L)
            scene.greet(pair.first, pair.second)
            runCatching { stage.friendships?.met(pair.first, pair.second) }
            delay(3.seconds)
        } finally {
            if (!stage.dragging && stage.homes == homes) stage.motion.retarget(homes)
            outing.value = null
        }
    }
}

private fun GreetingScene.canVisit() = statsFor == null && state.pointer == null &&
    !state.typing && !state.hydrating && !state.connection.unsettled

private fun CastStage.chooseHost(visitor: String, others: List<String>): String? {
    val start = homes[visitor] ?: return null
    val friend = friendships?.preferredFriend(visitor)
    return others.filter { it in homes }.sortedBy { (homes.getValue(it) - start).getDistance() }
        .take(3).let { nearby -> friend?.takeIf { it in nearby } ?: nearby.randomOrNull() }
}

internal fun CastStage.visitSpot(visitor: String, host: String): Offset? {
    val room = field ?: return null
    val body = bodies.firstOrNull { it.id == visitor } ?: return null
    val start = homes[visitor]
    val destination = homes[host]
    if (start == null || destination == null) return null
    val blocked = room.guards + bodies.filterNot { it.id == visitor }.mapNotNull { other ->
        homes[other.id]?.let { CastRules.bodyRect(other, it) }
    }
    val toward = destination - start
    val side = Offset(-toward.y, toward.x)
    val steps = listOf(toward, toward + side, toward - side, side, -side)
    return steps.map { direction ->
        val stride = body.tile * 0.4f / direction.getDistance().coerceAtLeast(1f)
        CastRules.keepInside(body, start + direction * stride, room)
    }.filter { (it - start).getDistance() > body.tile * 0.08f }
        .filter { clearPath(body, start, it, blocked) }
        .minByOrNull { (it - destination).getDistance() } ?: start
}

private fun clearPath(body: CastBody, start: Offset, end: Offset, blocked: List<Rect>): Boolean {
    val a = CastRules.bodyRect(body, start)
    val b = CastRules.bodyRect(body, end)
    val swept = Rect(minOf(a.left, b.left), minOf(a.top, b.top), maxOf(a.right, b.right), maxOf(a.bottom, b.bottom))
    return blocked.none { CastRules.overlaps(swept, it) }
}
