package ca.oculair.baken.data.node.managed.turn

import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.node.carrier.DeviceJoinWireFailure
import ca.oculair.baken.data.node.carrier.HolderTurnFrame

internal class InvalidHolderAnswer : IllegalArgumentException()

internal suspend fun collectHolderAnswer(
    id: RequestId, onAccepted: () -> Unit = {}, allowCompletedReplay: Boolean = false, read: suspend () -> HolderTurnFrame?,
): HolderTurnResult {
    var accepted = false
    var bytes = 0
    val answer = StringBuilder()
    while (true) {
        val frame = read() ?: throw DeviceJoinWireFailure()
        requireHolderAnswer(frame.id == id)
        val terminal = when (frame) {
            is HolderTurnFrame.Accepted -> {
                requireHolderAnswer(!accepted)
                accepted = true
                onAccepted()
                null
            }
            is HolderTurnFrame.Answer -> {
                bytes += frame.text.encodeToByteArray().size
                requireHolderAnswer(accepted && bytes <= 262_144)
                answer.append(frame.text)
                null
            }
            is HolderTurnFrame.Completed -> {
                requireHolderAnswer(accepted || allowCompletedReplay)
                HolderTurnResult.Answer(answer.toString())
            }
            is HolderTurnFrame.Refused -> refused(frame.reason)
            // The holder had taken the question, so nobody can say that nothing ran.
            is HolderTurnFrame.Failed -> HolderTurnResult.Unknown(frame.reason)
            is HolderTurnFrame.Request -> throw InvalidHolderAnswer()
        }
        if (terminal != null) {
            requireHolderAnswer(read() == null)
            return terminal
        }
    }
}

private fun refused(reason: String) = HolderTurnResult.Refused(reason)

private fun requireHolderAnswer(valid: Boolean) {
    if (!valid) throw InvalidHolderAnswer()
}
