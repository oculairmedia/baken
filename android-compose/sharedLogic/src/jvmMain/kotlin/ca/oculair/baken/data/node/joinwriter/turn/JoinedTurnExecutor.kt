package ca.oculair.baken.data.node.joinwriter.turn

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.carrier.HolderTurnFrame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface JoinedTurnAdmission {
    data class Rejected(val frame: HolderTurnFrame) : JoinedTurnAdmission
    data class Replay(val frames: List<HolderTurnFrame>) : JoinedTurnAdmission
    data class Reserved(
        val run: suspend (HolderTurnFrame.Request, suspend () -> Unit) -> List<HolderTurnFrame>,
        val journal: JoinedTurnJournal,
        val accepted: () -> Unit = {},
    ) : JoinedTurnAdmission
}

internal fun HolderTurnFrame.Request.refuse(reason: String) =
    JoinedTurnAdmission.Rejected(HolderTurnFrame.Refused(id, reason))

internal class JoinedTurnExecutor(
    private val reserve: (HolderTurnFrame.Request) -> JoinedTurnAdmission,
    private val release: (AgentId) -> Unit,
    private val ownerScope: CoroutineScope? = null,
    private val lifetime: Job? = null,
) : HolderExecutor {
    override suspend fun execute(request: HolderTurnFrame.Request, emit: suspend (HolderTurnFrame) -> Unit) {
        when (val admission = reserve(request)) {
            is JoinedTurnAdmission.Replay -> admission.frames.forEach { emit(it) }
            is JoinedTurnAdmission.Rejected -> emit(admission.frame)
            is JoinedTurnAdmission.Reserved -> executeReserved(request, admission, emit)
        }
    }

    override suspend fun submit(request: HolderTurnFrame.Request): HolderTurnFrame {
        val owner = ownerScope ?: return HolderTurnFrame.Refused(request.id, "runtime unavailable")
        val job = lifetime ?: return HolderTurnFrame.Refused(request.id, "runtime unavailable")
        return when (val admission = reserve(request)) {
        is JoinedTurnAdmission.Rejected -> when (val frame = admission.frame) {
            is HolderTurnFrame.Completed -> HolderTurnFrame.Accepted(request.id)
            is HolderTurnFrame.Failed -> HolderTurnFrame.Refused(request.id, frame.reason)
            else -> frame
        }
        is JoinedTurnAdmission.Replay -> admission.frames.first()
        is JoinedTurnAdmission.Reserved -> submitReserved(request, admission, owner, job)
        }
    }

    private suspend fun submitReserved(
        request: HolderTurnFrame.Request, admission: JoinedTurnAdmission.Reserved, owner: CoroutineScope, job: Job,
    ): HolderTurnFrame {
        val reply = CompletableDeferred<HolderTurnFrame>()
        val work = owner.launch(job + Dispatchers.IO) {
            executeReserved(request, admission) { frame ->
                when (frame) {
                    is HolderTurnFrame.Accepted, is HolderTurnFrame.Refused -> reply.complete(frame)
                    is HolderTurnFrame.Failed -> reply.complete(HolderTurnFrame.Refused(frame.id, frame.reason))
                    else -> Unit
                }
            }
        }
        work.invokeOnCompletion { reply.complete(HolderTurnFrame.Refused(request.id, "runtime unavailable")) }
        return reply.await()
    }

    private suspend fun executeReserved(
        request: HolderTurnFrame.Request,
        admission: JoinedTurnAdmission.Reserved,
        emit: suspend (HolderTurnFrame) -> Unit,
    ) {
        try {
            // The child has its own timeout. The transport no longer owns its lifetime.
            withContext(NonCancellable) { runToJournal(request, admission, emit) }
        } finally {
            release(request.agent)
        }
    }

    private suspend fun runToJournal(
        request: HolderTurnFrame.Request,
        admission: JoinedTurnAdmission.Reserved,
        emit: suspend (HolderTurnFrame) -> Unit,
    ) {
        var linkLost = false
        val frames = try {
            admission.run(request) {
                admission.accepted()
                // A cancelled stream is not cancellation of the admitted turn.
                runCatching { emit(HolderTurnFrame.Accepted(request.id)) }.onFailure { failure ->
                    if (failure !is Exception) throw failure
                    linkLost = true
                }
            }
        } catch (_: java.io.IOException) {
            request.failed("holder history unavailable")
        }
        val terminal = store(admission.journal, frames)
        if (linkLost) return
        frames.dropLast(1).forEach { emit(it) }
        emit(terminal)
    }

    private suspend fun store(journal: JoinedTurnJournal, frames: List<HolderTurnFrame>): HolderTurnFrame = try {
        val chunks = frames.filterIsInstance<HolderTurnFrame.Answer>().map { it.text }
        withContext(Dispatchers.IO) { journal.finish(frames.last(), chunks) }
        frames.last()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        HolderTurnFrame.Failed(frames.last().id, "unknown outcome")
    }
}
