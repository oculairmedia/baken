package ca.oculair.baken.data.transport.appserver

import ca.oculair.baken.data.transport.appserver.connection.AppServerNotConnectedException
import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.transport.appserver.turn.AppServerStopOutcome
import ca.oculair.baken.data.transport.appserver.turn.AppServerTurnId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Asks the App Server to cancel exactly [turn] in [runtime]. Never retries and never names another turn. */
internal suspend fun AppServerClient.abortTurn(
    runtime: AppServerRuntimeScope,
    turn: AppServerTurnId,
    requestId: RequestId,
): AppServerStopOutcome = try {
    val client = currentConnection
    if (client is DefaultAppServerClient) client.discoverNamedStop()
    if (client.serverInfo.value?.capability("turn_authority_v1") == true) {
        client.sendNamedStop(runtime, turn, requestId)
    } else {
        AppServerStopOutcome.Unsupported
    }
} catch (_: AppServerNotConnectedException) {
    AppServerStopOutcome.Failed("not_sent")
}

private suspend fun AppServerClient.sendNamedStop(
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

/** Queries capability information without making a Stop delivery claim. */
internal suspend fun AppServerClient.requestNamedStopInfo(requestId: RequestId) {
    try {
        appServerInfo(AppServerCommand.AppServerInfo(requestId.value))
    } catch (_: AppServerRequestTimeoutException) {
        // No capability was learned. Fail closed.
    } catch (_: AppServerRequestFailedException) {
        // The discovery request failed, not an abort.
    } catch (_: ClosedSendChannelException) {
        // The discovery request could not be delivered.
    } catch (_: CancellationException) {
        currentCoroutineContext().ensureActive()
    }
}
