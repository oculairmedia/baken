package com.letta.mobile.ui.mascot.sync

import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Runs [load] once, single-flight, admitted through [gate]: the first caller of [ensure] runs it,
 * and every caller that arrives while it is in flight waits on that same load instead of returning
 * early to something that does not exist yet. It counts as loaded only once [load] has returned. A
 * load that is cancelled - the surface that asked left composition - or that throws counts for
 * nothing: the slot is cleared, so a caller that was waiting on it (or the next one) runs [load]
 * itself instead of waiting forever.
 *
 * Used from composition effects, i.e. the UI thread on every host: [load] returns to the caller's
 * dispatcher, so the state is only ever read and written there.
 */
internal class SingleFlightLoad(
    private val gate: Semaphore,
    private val load: suspend () -> Unit,
) {
    private var loaded = false

    /** The load in flight, which concurrent callers join; null when none is running. */
    private var inFlight: Job? = null

    /** Returns once a load has completed, running one if none has and none is in flight. */
    suspend fun ensure() {
        while (!loaded) {
            val flight = inFlight
            // join, not await: the owner's cancellation or failure is not this caller's - it loops
            // and loads itself. join throws only when this caller is the one cancelled.
            if (flight == null) runAsOwner() else flight.join()
        }
    }

    /** Forgets a finished load and loads again; a load already in flight is simply joined. */
    suspend fun reload() {
        if (inFlight == null) loaded = false
        ensure()
    }

    /** Runs [load] as the one in-flight load; whatever the outcome, waiters are released to re-check. */
    private suspend fun runAsOwner() {
        val flight = Job()
        inFlight = flight
        try {
            gate.withPermit { load() }
            loaded = true
        } finally {
            inFlight = null
            flight.complete()
        }
    }
}
