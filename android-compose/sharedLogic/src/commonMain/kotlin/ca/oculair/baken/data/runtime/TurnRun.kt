package ca.oculair.baken.data.runtime

import ca.oculair.baken.runtime.RuntimeEventDraft
import ca.oculair.baken.runtime.TurnCommand

/**
 * One `runTurn` call as its exit-path steps see it: the command, the lease it
 * holds, the release record every exit writes, and the sink its drafts go to.
 */
internal class TurnRun(
    val command: TurnCommand,
    val lease: LeaseRef,
    val release: TurnReleaseRecord,
    val emit: suspend (RuntimeEventDraft) -> Unit,
)
