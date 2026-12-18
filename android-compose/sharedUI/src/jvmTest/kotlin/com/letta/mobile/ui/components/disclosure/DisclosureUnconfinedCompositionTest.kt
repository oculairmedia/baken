package com.letta.mobile.ui.components.disclosure

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import com.letta.mobile.data.transport.appserver.AppServerBackgroundProcess
import com.letta.mobile.ui.chat.surface.composer.BackgroundProcessShelf
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.jetbrains.compose.resources.ResourceCaches
import org.jetbrains.compose.resources.clearBlocking

// letta-mobile-zwe03
/**
 * A disclosure line must compose on a thread that is inside an active unconfined
 * event loop, with nothing loaded yet. That is how the v1 Compose test rule recomposes when a
 * collector on another thread wakes the Recomposer: the frame clock starts the frame inline, so the
 * composing thread is running an unconfined loop. Compose Multiplatform 1.13's `stringResource` then
 * queues its loader on that loop and parks the same thread waiting for it (CMP-11210): the thread
 * never wakes, holds the composition lock, and the Activity's dispose waits on that lock forever.
 * CI run 50289339439 timed out that way in SharedChatSubagentLauncherTest.
 *
 * Composition runs on a daemon thread and the test waits with a bound, so a regression fails here
 * instead of hanging the test JVM.
 */
class DisclosureUnconfinedCompositionTest {
    @OptIn(ExperimentalResourceApi::class)
    @Test
    fun theRunningTasksDisclosureComposesInsideAnActiveUnconfinedLoopWithNothingLoaded() {
        ResourceCaches.clearBlocking()
        val composed = FutureTask {
            val scene = ImageComposeScene(width = 360, height = 240, density = Density(1f)) {
                MaterialTheme { BackgroundProcessShelf(listOf(AppServerBackgroundProcess("p1", type = "bash")), onStop = {}) }
            }
            try {
                scene.render(0L)
            } finally {
                scene.close()
            }
        }
        val composer = thread(name = "disclosure-unconfined-composer", isDaemon = true) {
            CoroutineScope(Dispatchers.Unconfined).launch { composed.run() }
        }
        try {
            composed.get(COMPOSE_BOUND_SECONDS, TimeUnit.SECONDS)
        } catch (timeout: TimeoutException) {
            val stack = composer.stackTrace.joinToString("\n") { "\tat $it" }
            throw AssertionError("composition never finished; the composing thread is parked at:\n$stack", timeout)
        }
    }

    private companion object {
        /** Far above a cold composition of one line; a parked thread never finishes. */
        const val COMPOSE_BOUND_SECONDS = 30L
    }
}
