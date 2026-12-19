package ca.oculair.baken.web.iroh

import ca.oculair.baken.data.canvas.CanvasRelayLink
import ca.oculair.baken.data.model.HostId
import ca.oculair.baken.data.model.IrohServerAddress
import ca.oculair.baken.data.transport.appserver.AppServerChannel
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

internal class IrohWasmAppServerTransport private constructor(
    private val bridge: IrohWasmBridge,
    private val parentScope: CoroutineScope,
    private val primaryHost: HostId?,
) : AppServerTransport {
    private val control = MutableSharedFlow<AppServerReceivedFrame>(extraBufferCapacity = FRAME_BUFFER)
    private val stream = MutableSharedFlow<AppServerReceivedFrame>(extraBufferCapacity = FRAME_BUFFER)
    private val connected = MutableStateFlow(true)
    private val failure = MutableStateFlow<String?>(null)
    private var controlPump: Job? = null
    private var streamPump: Job? = null
    private var closed = false
    private var authSent = false
    private var canLend = false
    private var revokeSibling: (() -> Unit)? = null

    override val controlFrames: Flow<AppServerReceivedFrame> = control.onSubscription { startControlPump() }
    override val streamFrames: Flow<AppServerReceivedFrame> = stream.onSubscription { startStreamPump() }
    override val isConnected: Flow<Boolean> = connected.asStateFlow()
    internal val failureReason: StateFlow<String?> = failure.asStateFlow()

    private fun startControlPump() {
        if (controlPump == null) {
            controlPump = parentScope.launch {
                pump(AppServerChannel.Control, bridge::pollControl, control)
            }
        }
    }

    private fun startStreamPump() {
        if (streamPump == null) {
            streamPump = parentScope.launch {
                pump(AppServerChannel.Stream, bridge::pollStream, stream)
            }
        }
    }

    override suspend fun sendControl(command: AppServerCommand) {
        check(connected.value && parentScope.isActive) { "Iroh App Server transport is disconnected" }
        if (command is AppServerCommand.Auth) {
            if (authSent) retireSibling()
            canLend = !authSent && command.token.isEmpty()
            authSent = true
        }
        bridge.sendControl(IrohWireFrame(AppServerProtocol.encodeCommand(command)))
    }

    /** A canvas relay stream to [hostId], this transport's host, from the same endpoint (letta-mobile-ckmub.17.9). */
    suspend fun openCanvasRelay(hostId: HostId): CanvasRelayLink {
        check(connected.value) { "Iroh App Server transport is disconnected" }
        return IrohWasmCanvasRelayLink(hostId, bridge.openCanvasRelay())
    }

    /** A second read channel on the same identity. Its owner supplies the independently paired target. */
    internal suspend fun <T : Any> withSibling(
        primary: HostId,
        target: HostId,
        use: suspend CoroutineScope.(AppServerTransport, () -> Boolean) -> T?,
    ): T? {
        val selected = primaryHost == primary && target != primary
        val eligible = selected && canLend && revokeSibling == null
        if (!eligible || !live()) return null
        var lost = false
        return try {
            coroutineScope {
                ensureActive()
                val pending = bridge.beginSibling(target.value) ?: return@coroutineScope null
                val child = IrohWasmAppServerTransport(pending, this, primaryHost = null)
                val owner = this
                fun invalidate() {
                    lost = true
                    owner.cancel()
                }
                revokeSibling = ::invalidate
                try {
                    fun current() = canLend && live() && child.live()
                    if (!child.awaitDial() || !current()) return@coroutineScope null
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        child.connected.first { !it }
                        invalidate()
                    }
                    use(child, ::current).takeIf { current() }
                } finally {
                    coroutineContext.cancelChildren()
                    child.close()
                }
            }.takeIf { canLend && live() } // The primary may have closed during asynchronous child disposal.
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (!lost) throw cancelled
            null
        } finally {
            revokeSibling = null
        }
    }

    /** Invalidate outstanding reads before detach or reauthentication, even while a dial is in flight. */
    internal fun retireSibling() {
        canLend = false
        revokeSibling?.invoke()
    }

    private fun live(): Boolean = parentScope.isActive && connected.value && bridge.state() == IrohStreamState.CONNECTED

    private suspend fun awaitDial(): Boolean = try {
        withTimeoutOrNull(30.seconds) {
            bridge.awaitSibling()
            true
        } == true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: IllegalStateException) {
        false
    }

    suspend fun close() {
        if (closed) return
        closed = true
        retireSibling()
        connected.value = false
        withContext(NonCancellable) {
            controlPump?.cancelAndJoin()
            streamPump?.cancelAndJoin()
            bridge.close()
        }
    }

    private suspend fun pump(
        channel: AppServerChannel,
        poll: () -> IrohWireFrame?,
        destination: MutableSharedFlow<AppServerReceivedFrame>,
    ) {
        var pollIntervalMs = MIN_POLL_INTERVAL_MS
        try {
            while (currentCoroutineContext().isActive && !closed) {
                val raw = poll()
                if (raw != null) {
                    destination.emit(AppServerProtocol.decodeFrame(raw.text, channel))
                    pollIntervalMs = MIN_POLL_INTERVAL_MS
                    continue
                }
                when (bridge.state()) {
                    IrohStreamState.CONNECTED -> {
                        delay(pollIntervalMs.milliseconds)
                        pollIntervalMs = (pollIntervalMs * 2).coerceAtMost(MAX_POLL_INTERVAL_MS)
                    }
                    IrohStreamState.ERROR -> error(bridge.error() ?: "Iroh App Server stream failed")
                    IrohStreamState.ENDED -> return
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            failure.value = error.message ?: "Iroh App Server stream failed"
        } finally {
            retireSibling()
            connected.value = false
        }
    }

    companion object {
        private const val FRAME_BUFFER = 64
        private const val MIN_POLL_INTERVAL_MS = 10L
        private const val MAX_POLL_INTERVAL_MS = 100L

        /** Dials [address]; with [secretKeyHex] as that identity, else as this browser's persistent one. */
        suspend fun connect(address: IrohServerAddress, scope: CoroutineScope, secretKeyHex: String? = null): IrohWasmAppServerTransport =
            IrohWasmAppServerTransport(
                IrohWasmBridge.connect(address, secretKeyHex), scope,
                primaryHost = HostId(address.endpointIdHex).takeIf { secretKeyHex == null },
            )
    }
}
