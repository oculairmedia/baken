package com.letta.mobile.ui.mascot

import com.letta.mobile.avatar.core.HeadlessAvatarRuntime
import com.letta.mobile.avatar.core.model.MascotIdentity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * [MascotEntry.ensureLoaded] is single-flight: every surface that asks while a load is in flight
 * waits on that same load, and a load that is cancelled or fails is retried by the next caller, so
 * no surface is left drawing a mascot that never loaded.
 */
class MascotEntrySingleFlightTest {
    /** A load that waits on [gate]; [failNext] makes the next load throw instead. */
    private class GatedEntry : MascotEntry(HeadlessAvatarRuntime(), MascotIdentity.seeded("agent-a"), applyState = {}) {
        val gate = CompletableDeferred<Unit>()
        var failNext = false
        var started = 0
        var finished = 0

        override suspend fun load() {
            started++
            if (failNext) {
                failNext = false
                error("the scene could not be created")
            }
            gate.await()
            finished++
        }

        override fun writeIdentity(identity: MascotIdentity) = Unit

        override fun dispose() = Unit
    }

    @Test
    fun aSurfaceThatLeavesMidLoadDoesNotLeaveTheOtherBlank() = runTest {
        val entry = GatedEntry()
        val leaving = launch { entry.ensureLoaded() }
        runCurrent()
        val staying = async { entry.ensureLoaded() }
        runCurrent()
        assertEquals(1, entry.started, "the second surface joins the load in flight instead of starting its own")
        assertFalse(staying.isCompleted, "and does not return before the mascot exists")

        leaving.cancel()
        runCurrent()
        assertEquals(2, entry.started, "the waiting surface runs the load the leaving one abandoned")

        entry.gate.complete(Unit)
        staying.await()
        assertEquals(1, entry.finished, "so the surface that stayed gets a loaded mascot")
    }

    @Test
    fun concurrentSurfacesShareOneLoad() = runTest {
        val entry = GatedEntry()
        val first = async { entry.ensureLoaded() }
        val second = async { entry.ensureLoaded() }
        runCurrent()
        entry.gate.complete(Unit)
        first.await()
        second.await()
        assertEquals(1, entry.started, "one load serves every surface")
        entry.ensureLoaded()
        assertEquals(1, entry.started, "and a later surface finds the mascot already loaded")
    }

    @Test
    fun aLoadThatThrowsIsRetriedByTheNextSurface() = runTest {
        val entry = GatedEntry()
        entry.failNext = true
        val escaped = runCatching { entry.ensureLoaded() }.exceptionOrNull()
        assertTrue(escaped is IllegalStateException, "the failure reaches the caller that ran the load")

        entry.gate.complete(Unit)
        entry.ensureLoaded()
        assertEquals(2, entry.started, "the failed load does not stand as the entry's load")
        assertEquals(1, entry.finished)
    }
}
