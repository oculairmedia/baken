package ca.oculair.baken.data.transport.appserver

import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.transport.appserver.turn.AppServerStopOutcome
import ca.oculair.baken.data.transport.appserver.turn.AppServerTurnId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Asks the App Server to cancel exactly [turn] in [runtime]. Never retries and never names another turn. */
suspend fun AppServerClient.abortTurn(
    runtime: AppServerRuntimeScope,
    turn: AppServerTurnId,
    requestId: RequestId,
): AppServerStopOutcome = try {
    val response = abort(AppServerCommand.AbortMessage(runtime, requestId.value, turnId = turn))
    when {
        response.requestId != requestId.value || response.runtime != runtime -> AppServerStopOutcome.Pending
        !response.success -> AppServerStopOutcome.Failed(response.error)
        response.aborted -> AppServerStopOutcome.Stopped
        response.reason == "stale_turn" -> AppServerStopOutcome.StaleTurn
        else -> AppServerStopOutcome.NotStopped
    }
} catch (_: AppServerRequestTimeoutException) {
    AppServerStopOutcome.Pending
} catch (_: AppServerRequestFailedException) {
    AppServerStopOutcome.Pending
} catch (_: ClosedSendChannelException) {
    AppServerStopOutcome.Pending
} catch (_: CancellationException) {
    currentCoroutineContext().ensureActive()
    AppServerStopOutcome.Pending
}
