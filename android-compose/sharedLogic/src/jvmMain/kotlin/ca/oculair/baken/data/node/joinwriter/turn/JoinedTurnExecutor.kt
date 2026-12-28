package ca.oculair.baken.data.node.joinwriter.turn

import ca.oculair.baken.data.node.joinwriter.JoinedSession
import ca.oculair.baken.data.node.joinwriter.JoinedChild
import ca.oculair.baken.data.node.carrier.HolderTurnFrame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal sealed interface JoinedTurnAdmission {
    data class Rejected(val frame: HolderTurnFrame) : JoinedTurnAdmission
    data class Reserved(val child: JoinedChild, val journal: JoinedTurnJournal) : JoinedTurnAdmission
}

internal fun HolderTurnFrame.Request.refuse(reason: String) =
    JoinedTurnAdmission.Rejected(HolderTurnFrame.Refused(id, reason))

internal class JoinedTurnExecutor(private val session: JoinedSession) : HolderExecutor {
    override suspend fun execute(request: HolderTurnFrame.Request, emit: suspend (HolderTurnFrame) -> Unit) {
        when (val admission = session.reserveTurn(request)) {
            is JoinedTurnAdmission.Rejected -> emit(admission.frame)
            is JoinedTurnAdmission.Reserved -> executeReserved(request, admission, emit)
        }
    }

    private suspend fun executeReserved(
        request: HolderTurnFrame.Request,
        admission: JoinedTurnAdmission.Reserved,
        emit: suspend (HolderTurnFrame) -> Unit,
    ) {
        try {
            var linkLost = false
            val frames = admission.child.runTurn(request) {
                try {
                    emit(HolderTurnFrame.Accepted(request.id))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    linkLost = true
                }
            }
            val terminal = store(admission.journal, frames.last())
            if (linkLost) return
            frames.dropLast(1).forEach { emit(it) }
            emit(terminal)
        } finally {
            session.releaseTurn(request.agent)
        }
    }

    private suspend fun store(journal: JoinedTurnJournal, terminal: HolderTurnFrame): HolderTurnFrame = try {
        withContext(Dispatchers.IO) { journal.finish(terminal) }
        terminal
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        HolderTurnFrame.Failed(terminal.id, "unknown outcome")
    }
}
