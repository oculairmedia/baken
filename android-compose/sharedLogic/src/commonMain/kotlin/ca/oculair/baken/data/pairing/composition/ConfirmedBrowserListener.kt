package ca.oculair.baken.data.pairing.composition

import ca.oculair.baken.data.pairing.PairedHost
import ca.oculair.baken.data.pairing.confirmed.ConfirmedHost
import ca.oculair.baken.data.pairing.confirmed.ConfirmedHostSession
import ca.oculair.baken.data.pairing.join.JoinListener
import ca.oculair.baken.data.pairing.join.JoinNodeId
import ca.oculair.baken.data.pairing.join.machine.BrowserAdmissionListener
import ca.oculair.baken.data.pairing.join.machine.BrowserJoinState
import ca.oculair.baken.data.transport.identity.TransportPeerId
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Only the listener that issued the QR can complete the comparison for this login. */
internal class ConfirmedBrowserListener(
    private val listener: JoinListener,
    private val session: ConfirmedHostSession,
    private val login: ConfirmedHostSession.BrowserLogin,
    private val readDevice: suspend () -> TransportPeerId?,
    private val stage: suspend (PairedHost) -> (() -> Unit),
) : BrowserAdmissionListener, JoinListener by listener {
    private val device = listener.self
    private var reviewed: JoinNodeId? = null
    private var attempt: ConfirmedHostSession.Attempt? = null

    override fun begin(waiting: BrowserJoinState.Waiting) {
        check(attempt == null && waiting.request.browser == device && listener.self == device)
        reviewed = waiting.host
        attempt = session.begin(TransportPeerId(waiting.host.hex), login)
    }

    override suspend fun commit(admitted: BrowserJoinState.Admitted) {
        val mine = checkNotNull(attempt)
        check(admitted.request.browser == device && admitted.host == reviewed)
        val endpoint = admitted.host.hex
        val host = PairedHost(endpoint, endpoint)
        verify(mine)
        val activate = stage(host)
        verify(mine)
        check(mine.confirm(ConfirmedHost(TransportPeerId(endpoint), host.dialAddress), activate))
    }

    private suspend fun verify(mine: ConfirmedHostSession.Attempt) {
        currentCoroutineContext().ensureActive()
        val current = readDevice()
        currentCoroutineContext().ensureActive()
        check(mine.owns(TransportPeerId(device.hex), current))
    }

    override fun abandon() {
        attempt?.close()
        attempt = null
    }
}
