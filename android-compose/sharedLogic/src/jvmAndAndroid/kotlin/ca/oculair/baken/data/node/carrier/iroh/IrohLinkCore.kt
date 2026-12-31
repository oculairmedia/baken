package ca.oculair.baken.data.node.carrier.iroh

import ca.oculair.baken.data.node.carrier.NodeCallLane
import ca.oculair.baken.data.node.carrier.NodeCarrierException
import ca.oculair.baken.data.node.carrier.NodeCarrierFailure
import ca.oculair.baken.data.node.carrier.NodeFrame
import ca.oculair.baken.data.node.carrier.NodeLinkClosure
import ca.oculair.baken.data.transport.iroh.IrohFrameCodec
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import ca.oculair.baken.util.runCatchingCancellable
import computer.iroh.BiStream
import computer.iroh.Connection
import computer.iroh.RecvStream
import computer.iroh.SendStream
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * What both ends of an Iroh link share: the QUIC connection, the one closure, the coroutines that read its streams,
 * and what must end when the link ends. The closure is set exactly once, before any lane completes, so a collector
 * that sees its lane complete because the link ended always finds the closure set.
 *
 * A framing violation ([IrohFrameCodec.ProtocolException]) fails an individual call with the codec's exception.
 * A violation on the shell's permanent control or push lane loses the link. On the node's end ([violationsEndTheLane])
 * the node handles a control error itself. Non-object frames still close the whole link as [MALFORMED_FRAME].
 */
internal class IrohLinkCore(
    private val connection: Connection,
    parent: CoroutineScope,
    private val violationsEndTheLane: Boolean = false,
) {
    private val job = SupervisorJob(parent.coroutineContext[Job])
    private val closureState = MutableStateFlow<NodeLinkClosure?>(null)
    private val onEnd = CopyOnWriteArrayList<() -> Unit>()

    /** The link's coroutines (stream readers, the close watcher); cancelled when the link ends. */
    /** Negotiated separately for every connection, shared across its lanes. */
    @Volatile var receiveGzip = false
    @Volatile var sendGzip = false

    @Suppress("NoDetachedCoroutineLifecycle") // A child of the caller's scope; the link's end cancels its job.
    val scope: CoroutineScope = CoroutineScope(parent.coroutineContext + job)

    /** Null while the link is open; then why it ended. */
    val closure: StateFlow<NodeLinkClosure?> = closureState.asStateFlow()

    /** Watches the connection and ends the link with the closure the transport reports when it goes away. */
    fun watchConnection() {
        val watcher = scope.launch {
            val reason = runCatchingCancellable { connection.closed() }.getOrNull() ?: return@launch
            end(IrohCloseReasons.closureOf(reason))
        }
        // Cancelling the wait leaves the QUIC connection open, even if the watcher never started.
        watcher.invokeOnCompletion { cause ->
            if (!peerClosed()) {
                close(if (cause is CancellationException) NodeLinkClosure.NORMAL else NodeLinkClosure.LOST)
            }
        }
    }

    /** Runs [action] when the link ends (at once if it already has). */
    fun whenEnded(action: () -> Unit) {
        onEnd += action
        if (closureState.value != null && onEnd.remove(action)) action()
    }

    /** Ends the link with [closure] and closes the connection with its code and reason. Idempotent. */
    fun close(closure: NodeLinkClosure) {
        if (!closureState.compareAndSet(null, closure)) return
        runCatching { connection.close(closure.code, closure.reason.encodeToByteArray()) }
        finish()
    }

    /** Ends the link with a closure the transport reported (the other end closed, or the connection was lost). */
    private fun end(closure: NodeLinkClosure) {
        if (!closureState.compareAndSet(null, closure)) return
        finish()
    }

    private fun finish() {
        onEnd.forEach { action -> if (onEnd.remove(action)) runCatching { action() } }
        job.cancel()
    }

    /** The exception every write and open throws once the link ended. */
    fun closed(): NodeCarrierException =
        NodeCarrierException(NodeCarrierFailure.Closed(closureState.value ?: NodeLinkClosure.LOST))

    /** Writes [frame] on [send] under [mutex]; [frameParts] lets a frame over one Iroh frame go as `frame_part`s. */
    suspend fun write(send: SendStream, mutex: Mutex, frame: NodeFrame, frameParts: Boolean, method: String? = null) =
        writeTo(mutex, permanent = false) {
            IrohFrameCodec.writeLogical(
                send, frame.encode(), frameParts,
                sendGzip && frame.type != "auth_response" && frame.type != "auth", method ?: frame.type.orEmpty(),
            )
        }

    /** Publish a broken permanent writer before another queued write can enter the same stream. */
    internal suspend fun writeTo(mutex: Mutex, permanent: Boolean, write: suspend () -> Unit) {
        mutex.withLock {
            val thrown: Throwable = if (closureState.value != null) {
                closed()
            } else {
                val failure = runCatchingCancellable(write).exceptionOrNull() ?: return@withLock
                if (failure !is Exception || failure is IrohFrameCodec.FrameTooLargeException) {
                    failure
                } else {
                    if (!peerClosed() && permanent) close(NodeLinkClosure.LOST)
                    closed()
                }
            }
            throw thrown
        }
    }

    /**
     * Reads frames from [recv] into [sink] until the stream ends or the link does. A reset can end one stream while
     * the connection stays open. Losing a permanent shell lane ends the link, while a call fails on its own. A frame
     * that is not a JSON object ends the link as [MALFORMED_FRAME]: it may have carried a request id, and a dropped
     * request would leave its caller waiting for ever. A full [sink] suspends the read, so the other end is held by QUIC
     * flow control. [closeAtEnd] closes [sink] when the stream ends, for a call lane (and the node's control lane); the
     * shell's control and push lanes close with the link.
     */
    fun read(recv: RecvStream, sink: SendChannel<NodeFrame>, maxReassembledBytes: () -> Int, closeAtEnd: Boolean) =
        readFrom({ recv.read(it) }, sink, maxReassembledBytes, closeAtEnd)

    /** [read] over any byte [source] (up to the given count per call, empty once the stream ended). */
    internal fun readFrom(
        source: suspend (UInt) -> ByteArray,
        sink: SendChannel<NodeFrame>,
        maxReassembledBytes: () -> Int,
        closeAtEnd: Boolean,
    ): Job {
        val reader = scope.launch {
            val failure = runCatchingCancellable {
                readFrames(source, maxReassembledBytes, { receiveGzip }) { text ->
                    val frame = decode(text) ?: return@readFrames close(MALFORMED_FRAME)
                    sink.send(frame)
                }
            }.exceptionOrNull()
            when {
                failure is Exception -> readFailed(sink, closeAtEnd, failure)
                failure != null -> throw failure
                !closeAtEnd -> readFailed(sink, closeAtEnd, null)
            }
        }
        if (closeAtEnd) closeWithReader(reader, sink)
        return reader
    }

    /** Either half of a stream can fail before the close watcher wakes. Preserve the peer's closure. */
    private fun peerClosed(): Boolean {
        if (closureState.value != null) return true
        val reason = runCatching { connection.closeReason() }.getOrNull() ?: return false
        end(IrohCloseReasons.closureOf(reason))
        return true
    }

    private fun readFailed(sink: SendChannel<NodeFrame>, closeAtEnd: Boolean, failure: Exception?) {
        if (peerClosed()) return
        val laneViolation = violationsEndTheLane && failure is IrohFrameCodec.ProtocolException
        if (closeAtEnd || laneViolation) {
            sink.close(failure)
        } else {
            close(NodeLinkClosure.LOST)
        }
    }

    /** Close on the first of link shutdown and reader completion, including cancellation before the reader starts. */
    private fun closeWithReader(reader: Job, sink: SendChannel<NodeFrame>) {
        val closeSink: () -> Unit = { sink.close() }
        whenEnded(closeSink)
        reader.invokeOnCompletion {
            // A long-lived link must not keep a completed call's buffer and stream reachable.
            if (onEnd.remove(closeSink)) closeSink()
        }
    }

    companion object {
        /** The largest plain Iroh frame, and the largest one `frame_part` piece. */
        const val MAX_FRAME_BYTES: Int = IrohFrameCodec.DEFAULT_MAX_FRAME_BYTES

        private const val READ_CHUNK_BYTES = 8192

        /** Frames read ahead of the node on one lane, and call lanes accepted ahead of it, before the read waits. */
        const val LANE_BUFFER: Int = 8

        /** The closure for a frame that is not a JSON object. */
        val MALFORMED_FRAME: NodeLinkClosure = NodeLinkClosure(4400L, "malformed_frame")

        /** Decodes the frames [source] yields, in order, until it reports the stream's end. Holds no link state. */
        private suspend fun readFrames(
            source: suspend (UInt) -> ByteArray,
            maxReassembledBytes: () -> Int,
            gzip: () -> Boolean,
            onFrame: suspend (String) -> Unit,
        ) {
            val decoder = IrohFrameCodec.Decoder(MAX_FRAME_BYTES, maxReassembledBytes).apply { gzipAllowed = gzip }
            while (true) {
                val chunk = source(READ_CHUNK_BYTES.toUInt())
                if (chunk.isEmpty()) break
                decoder.feed(chunk).forEach { onFrame(it) }
            }
            decoder.finish()
        }

        /** The frame [text] holds, or null (logged) when it is not a JSON object. */
        private fun decode(text: String): NodeFrame? = runCatching { NodeFrame.decode(text) }.getOrElse {
            Telemetry.event("IrohNodeCarrier", "frame.malformed", "bytes" attr text.length, level = Telemetry.Level.WARN)
            null
        }
    }
}

/**
 * One call lane over one QUIC bi-stream, from either end. Its reader starts at once and buffers up to
 * [IrohLinkCore.LANE_BUFFER] of the other end's frames until [incoming] is collected, then waits; [incoming]
 * completes when the other end finishes sending or the link ends.
 */
internal class IrohCallLane(
    private val core: IrohLinkCore,
    stream: BiStream,
    private val frameParts: () -> Boolean,
    maxReassembledBytes: () -> Int,
) : NodeCallLane {
    private val received = Channel<NodeFrame>(IrohLinkCore.LANE_BUFFER)
    private val send: SendStream = stream.send()
    private val writeLock = Mutex()

    @Volatile
    private var finished = false

    val reader: Job = core.read(stream.recv(), received, maxReassembledBytes, closeAtEnd = true)

    private var method: String? = null
    override val incoming: Flow<NodeFrame> = received.receiveAsFlow().onEach { frame ->
        if (frame.type == "admin_rpc") method = (frame.json["method"] as? JsonPrimitive)?.content
    }

    override suspend fun send(frame: NodeFrame) {
        if (finished) throw NodeCarrierException(NodeCarrierFailure.Closed(core.closure.value ?: NodeLinkClosure.NORMAL))
        core.write(send, writeLock, frame, frameParts(), method ?: (frame.json["method"] as? JsonPrimitive)?.content)
    }

    override suspend fun finishSending() {
        if (finished) return
        finished = true
        writeLock.withLock { runCatching { send.finish() } }
    }
}

/**
 * The shell collects one response stream per call. Release its reader even if it is blocked on a full buffer.
 * Leave the node side alone: it collects the same lane twice, first for the request and then for cancellation.
 */
internal suspend fun openShellCall(lane: NodeCallLane, reader: Job, request: NodeFrame): NodeCallLane {
    var sent = false
    try {
        lane.send(request)
        sent = true
    } finally {
        if (!sent) {
            reader.cancel()
            withContext(NonCancellable) { runCatchingCancellable { lane.finishSending() } }
        }
    }
    return object : NodeCallLane by lane {
        override val incoming: Flow<NodeFrame> = lane.incoming.onCompletion { reader.cancel() }
    }
}

/**
 * Reads the application close code and reason out of the text the Iroh binding gives for a closed connection
 * (`closed by peer: auth_failures (code 4401)`). Only a close by the other end's application carries a numeric code;
 * anything else (a timeout, a reset, a transport error, a local endpoint shutdown) is [NodeLinkClosure.LOST].
 *
 * Text is all there is: the binding (`computer.iroh` 1.2.0, where these patterns were read) exposes a closed
 * connection only as `closed(): String` and `closeReason(): String`, with no code or reason values. A version bump
 * re-checks these patterns against `IrohCloseReasonsTest`, which covers every close the node makes.
 */
internal object IrohCloseReasons {
    private val withReason = Regex("""(?:closed|aborted) by peer: (.*) \(code (\d+)\)\s*$""", RegexOption.DOT_MATCHES_ALL)
    private val codeOnly = Regex("""(?:closed|aborted) by peer: (\d+)\s*$""")
    private val debugForm = Regex("""ApplicationClosed\(ApplicationClose \{ error_code: (\d+), reason: b"(.*)" \}\)""")

    /** The closure [reason] (the binding's `closed()` text) describes. */
    fun closureOf(reason: String?): NodeLinkClosure {
        val text = reason.orEmpty()
        withReason.find(text)?.let { match ->
            return closure(match.groupValues[2], match.groupValues[1])
        }
        codeOnly.find(text)?.let { match -> return closure(match.groupValues[1], "") }
        debugForm.find(text)?.let { match -> return closure(match.groupValues[1], match.groupValues[2]) }
        return NodeLinkClosure.LOST
    }

    private fun closure(code: String, reason: String): NodeLinkClosure =
        code.toLongOrNull()?.let { NodeLinkClosure(it, reason) } ?: NodeLinkClosure.LOST
}
