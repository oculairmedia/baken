package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.turn.TurnMachine.Event

import ca.oculair.baken.util.attr
import ca.oculair.baken.runtime.RuntimeEventDraft
import ca.oculair.baken.runtime.TurnCommand
import ca.oculair.baken.util.Telemetry

/**
 * Why a turn lease was released. Every exit of `AppServerTurnEngine.runTurn`
 * names one of these explicitly; there is no default that a failure can fall through to.
 *
 * The orphan-abort and queued-input-removal decisions ([OrphanedTurnAborter], [QueuedInputRemoval])
 * read these strings, and they are the `releaseReason` telemetry attribute, so the values are wire
 * for diagnostics and must not be renamed.
 */


/**
 * The release reason and cause of ONE turn lease. The first reason recorded
 * wins: the collector and the input path can both observe the same ending (a stream error cancels
 * the input wait; an input failure cancels the collector), and the one that saw it first knows why.
 */
internal class TurnReleaseRecord(private val lease: LeaseRef? = null) {
    private var standalone: String? = null
    val reason: String? get() = lease?.current?.releaseReason ?: standalone
    var cause: Throwable? = null
        private set

    fun record(reason: String, cause: Throwable? = null) {
        if (this.reason != null) return
        if (lease == null) standalone = reason else lease.slot.apply(Event.Exit(lease.token, reason))
        this.cause = cause
    }

    /**
     * The recorded reason. A lease released with none recorded is a missed exit path, so it is
     * reported (`activeTurn.releaseReasonMissing`) instead of passing for a normal completion.
     */
    fun reasonForRelease(key: TurnRuntimeKey): String = reason ?: run {
        Telemetry.event(
            "AppServerTurnEngine", "activeTurn.releaseReasonMissing",
            "key" attr key.toString(),
            level = Telemetry.Level.ERROR,
        )
        UNRECORDED
    }

    private companion object {
        const val UNRECORDED = "unrecorded"
    }
}

/** The Failed terminal a caller sees when [error] stopped the turn before its input was sent. */
internal fun TurnCommand.startFailedDraft(error: Throwable): RuntimeEventDraft =
    failedDraft("App Server turn could not start: ${error.message ?: error::class.simpleName ?: "unknown error"}")
