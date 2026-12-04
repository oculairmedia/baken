package com.letta.mobile.desktop

import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * Desktop must resolve `Dispatchers.Main` to Nucleus's Tao main dispatcher, and that dispatcher
 * must actually run work.
 *
 * Whichever `MainDispatcherFactory` is on the classpath with the highest load priority owns
 * `Dispatchers.Main` for the whole process. The windows are Tao windows, so Compose renders on the
 * Tao main thread and Main has to be Tao's dispatcher. A Main dispatcher that only queues would
 * never execute its tasks and never fail: paging-compose hardcodes `Dispatchers.Main` as its
 * presenter dispatcher on desktop, so every paged list would sit on a permanent spinner with its
 * rows already loaded and no error anywhere. Outside the native event loop (as in this test) the
 * Tao dispatcher drains on its fallback thread, so the block must still run.
 */
class DesktopMainDispatcherTest {
    @Test
    fun mainDispatcherIsTaoAndActuallyRunsWork() = runBlocking {
        assertRunsOnTao(Dispatchers.Main)
    }

    @Test
    fun immediateMainDispatcherIsTaoAndActuallyRunsWork() = runBlocking {
        assertRunsOnTao(Dispatchers.Main.immediate)
    }

    private suspend fun assertRunsOnTao(dispatcher: CoroutineDispatcher) {
        // kotlinx-coroutines-test may wrap Main, so check where the work ran, not the class.
        val thread = withTimeout(SECONDS_10) { withContext(dispatcher) { Thread.currentThread().name } }
        assertTrue(thread.startsWith(TAO_FALLBACK_THREAD), "$dispatcher ran on $thread, not Nucleus's Tao fallback")
    }

    private companion object {
        // Generous on purpose: a wrong dispatcher does not run late, it never runs at all.
        const val SECONDS_10 = 10_000L

        // No native Tao loop runs in a unit test, so Tao's dispatcher drains on this thread.
        const val TAO_FALLBACK_THREAD = "Nucleus-Tao-Main-Fallback"
    }
}
