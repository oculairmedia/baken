package ca.oculair.baken.data.controller.node.iroh.feed

import ca.oculair.baken.data.controller.node.iroh.feed.history.FeedHistoryPending
import ca.oculair.baken.data.controller.node.iroh.feed.values.FeedEpoch
import ca.oculair.baken.data.controller.node.iroh.feed.values.NO_SEQ
import ca.oculair.baken.data.runtime.admitsParentStreamDelta
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope

import ca.oculair.baken.data.controller.node.iroh.feed.history.DefinitiveFeedHistoryFailure
import ca.oculair.baken.data.controller.node.iroh.InitiatorReplay
import ca.oculair.baken.data.controller.node.iroh.TurnJournal
import ca.oculair.baken.data.controller.node.iroh.TurnJournalWriter
import ca.oculair.baken.data.controller.node.iroh.feed.reply.JournalReplyPreview
import ca.oculair.baken.data.controller.node.iroh.feed.reply.SettledJournalReply
import ca.oculair.baken.data.feed.wire.ConversationFeedWire
import ca.oculair.baken.data.feed.wire.FeedCursor
import ca.oculair.baken.data.feed.wire.FeedPage
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.IdFormats
import ca.oculair.baken.data.model.MessageId
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The host's durable, per-conversation journal of turn events: one file per conversation in `directory`, one JSON line per
 * event, stamped with the host's [epoch] (new on every start, persisted so it only grows) and a per-conversation `seq` that
 * keeps growing across restarts. A null `directory` keeps everything in memory.
 *
 * It replaces the in-memory ring that parked a detached turn for its initiator's redial: finished turns now survive a
 * wrapper restart, and any authorized viewer can read the journal from `{epoch, seq}` ([page]). The journal records what the
 * host observed and invents nothing: a turn it never saw end is closed with `terminal_observed: false`, never a terminal delta.
 *
 * Writes never throw: a file that cannot be written leaves that conversation memory-only (telemetry says so), and a file that
 * does not decode is logged and reset.
 */
class FeedJournalStore internal constructor(
    directory: Path?,
    private val retention: FeedRetention,
    clock: () -> Long,
    ops: FileOps,
) : TurnJournal {
    constructor(
        directory: Path? = null,
        retention: FeedRetention = FeedRetention(),
        clock: () -> Long = System::currentTimeMillis,
    ) : this(directory, retention, clock, FileOps())

    private val lock = Any()
    private val root = FeedLogFiles.prepare(directory)
    private val files = FeedLogFiles(root, retention.diskCeilingBytes, ops)
    private val pendingRoot = FeedLogFiles.prepare(root?.resolve("pending"))
    private val pendingFiles = FeedLogFiles(pendingRoot, retention.diskCeilingBytes, ops)
    private val pendingFloors = FeedSeqFloors()
    private val history = HistoryImport()
    private val floors = FeedSeqFloors()

    /** This host start: above every epoch an earlier start issued, so a cursor from before a restart never matches. */
    private val issued = FeedEpochs.issue(root, clock())
    val epoch: Long = issued.epoch.value

    /**
     * Whether this start's epoch is on disk. If it is not, a later start could issue the same one and a cursor from this
     * start would match it, so the feed is not served ([FeedRoutes] answers it as unavailable).
     */
    val epochPersisted: Boolean = issued.persisted

    /**
     * Told after every entry a turn writes, outside the store lock, with the journal's key and its head before the write (the
     * seq a viewer that was caught up holds). The live push sets it; it must not block. The default does nothing.
     */
    @Volatile internal var onAppended: (JournalKey, Long) -> Unit = { _, _ -> }

    /** A live settled reply, published outside the journal lock. This callback must not block. */
    @Volatile internal var onSettledReply: ((JournalKey, SettledJournalReply) -> Unit)? = null

    private val editor = FeedLogEditor(files, retention, FeedEpoch(epoch))
    private val pendingEditor = FeedLogEditor(pendingFiles, retention, FeedEpoch(epoch))
    private val pending = FeedLogCache(retention.maxLoadedLogs, pendingFloors, pendingEditor)
    private val provisionalEpoch = epoch xor Long.MAX_VALUE
    private val provisionalPager = FeedPager(FeedEpoch(provisionalEpoch))
    private val pager = FeedPager(FeedEpoch(epoch))
    private val logs = FeedLogCache(retention.maxLoadedLogs, floors, editor)

    internal var historyWaitMs = HISTORY_WAIT_MS
    internal var historyScope: CoroutineScope? = null

    @Volatile internal var settledPrefix: ((JournalKey) -> List<JsonObject>)? = null

    override fun openTurn(agent: AgentId, conversation: ConversationId, turn: String): TurnJournalWriter {
        val key = JournalKey.of(agent, conversation)
        synchronized(lock) { history.scheduleImport(key, resolve(key)) }
        return JournalWriter(key, journalTurn(turn))
    }

    private enum class Authority { Absent, Buffered, Published }

    private inner class Journal(val authority: Authority, val log: FeedLog? = null) {
        val editor get() = if (authority == Authority.Buffered) pendingEditor else this@FeedJournalStore.editor
        val published get() = authority == Authority.Published
    }

    private fun resolve(key: JournalKey): Journal {
        loadedLog(key)?.let { return Journal(Authority.Published, it) }
        if (floors.floorFor(key) != NO_SEQ) return Journal(Authority.Absent)
        return history.pendingLog(key)?.let { Journal(Authority.Buffered, it) } ?: Journal(Authority.Absent)
    }

    override fun knowsTurn(agent: AgentId, conversation: ConversationId, turn: String): Boolean = synchronized(lock) {
        resolve(JournalKey.of(agent, conversation)).log?.turns?.get(journalTurn(turn))?.opened == true
    }

    override fun replayForInitiator(agent: AgentId, conversation: ConversationId, turn: String): InitiatorReplay? = synchronized(lock) {
        val key = JournalKey.of(agent, conversation)
        val turnId = journalTurn(turn)
        val log = resolve(key).log ?: return null
        val state = log.turns[turnId]
        if (state == null || !state.closed || !state.initiatorMissed || state.delivered) return null
        val own = log.entries.filter { it.turn == turnId }
        val skipped = own.count { it.pointer != null }
        if (skipped > 0) Telemetry.event(TAG, "replay.pointer_skipped", "count" attr skipped)
        // The user echo is the initiator's own prompt, which it re-owns; replaying it would only restate it.
        val replayed = own.filter { it.isStreamDelta && !it.isUserEcho }
        InitiatorReplay(replayed.map { it.payload.toString() }, state.terminalObserved) { delivered(key, turnId) }
    }

    /**
     * The agent the journal recorded as owning [conversation], or null when it holds nothing for it. The bare default
     * conversation belongs to every agent, so it has no recorded owner: its reader must name one.
     */
    override fun ownerOf(conversation: ConversationId): AgentId? = synchronized(lock) {
        if (conversation.value == IdFormats.DEFAULT_CONVERSATION_ID) return null
        (logs.keys() + pending.keys()).firstOrNull { it.conversationId == conversation }?.agentId
            ?: root?.let { FeedDirectory.ownerOnDisk(it, conversation) }
            ?: pendingRoot?.let { FeedDirectory.ownerOnDisk(it, conversation) }
    }

    /**
     * One page of [key]'s journal for a viewer whose last applied position is [from] (null: it has none). A page is a
     * `replay` of what follows the cursor, or a `snapshot` starting the retained journal over when the cursor is absent,
     * from another epoch, behind the compaction horizon or beyond the head.
     * This read does not start or wait for a history import.
     */
    fun page(key: JournalKey, from: FeedCursor?, limit: Int): FeedPage {
        return history.publishedPage(key, from, limit)
    }

    internal suspend fun subscribePage(key: JournalKey, from: FeedCursor?, limit: Int): FeedPage =
        history.subscribePage(key, from, limit, allowProvisional = true)

    internal fun pushPage(key: JournalKey, after: Long, limit: Int): FeedPage? = synchronized(lock) {
        val journal = resolve(key)
        val log = journal.log ?: return null
        if (journal.published) return pager.page(log, FeedCursor(epoch, after), limit)
        if (!history.isProvisional(key)) return null
        provisionalPager.page(log, FeedCursor(provisionalEpoch, after), limit)
    }

    /** The page of a conversation the journal knows nothing of: a snapshot of nothing at the host's epoch. */
    fun emptyPage(from: FeedCursor?): FeedPage = pager.page(null, from, 1)

    private inner class HistoryImport {
        private val provisional = LinkedHashSet<JournalKey>()

        fun isProvisional(key: JournalKey): Boolean = key in provisional

        private val imports = mutableMapOf<JournalKey, CompletableDeferred<Unit>>()

        fun publishedPage(key: JournalKey, from: FeedCursor?, limit: Int): FeedPage = synchronized(lock) {
                val journal = resolve(key)
                if (journal.authority == Authority.Buffered) throw IOException("Feed history unavailable")
                logs.trim()
                pager.page(journal.log, from, limit)
        }

        fun pendingLog(key: JournalKey): FeedLog? = pending[key] ?: pendingFiles.load(key, pendingFloors.floorFor(key))?.also {
            if (it.tornTail) pendingFiles.rewrite(it)
            pendingEditor.closeOrphaned(it)
            pending[key] = it
        }

        fun scheduleImport(key: JournalKey, journal: Journal): CompletableDeferred<Unit>? {
            val read = settledPrefix ?: return null
            val scope = checkNotNull(historyScope)
            if (journal.published || floors.floorFor(key) != NO_SEQ) return null
            return imports.getOrPut(key) {
                val completion = CompletableDeferred<Unit>()
                scope.launch(historyDispatcher) {
                    try {
                        importHistory(key, read)
                    } catch (failure: IOException) {
                        completion.completeExceptionally(failure)
                    }
                }
                    .invokeOnCompletion { failure ->
                        if (failure == null) completion.complete(Unit) else completion.completeExceptionally(failure)
                    }
                completion
            }
        }

        @Suppress("TooGenericExceptionCaught") // An injected history provider must never refuse turn admission.
        private fun importHistory(key: JournalKey, read: (JournalKey) -> List<JsonObject>) {
            try {
                val history = normalizePrefix(read(key))
                val published = synchronized(lock) { publish(key, history) }
                if (published) onAppended(key, NO_SEQ.value)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                noteHistoryFailure(key, failure)
                Telemetry.event(TAG, "prefix.unavailable", "class" attr failure::class.simpleName, level = Telemetry.Level.WARN)
                throw (failure as? IOException ?: IOException("Feed history unavailable", failure))
            } finally {
                synchronized(lock) { imports.remove(key) }
            }
        }

        private fun noteHistoryFailure(key: JournalKey, failure: Exception) {
            if (failure !is DefinitiveFeedHistoryFailure) return
            synchronized(lock) {
                provisional.add(key)
                if (provisional.size > 1024) provisional.remove(provisional.first())
            }
        }

        private fun publish(key: JournalKey, history: List<JsonObject>): Boolean {
            val current = resolve(key)
            if (current.published) return false
            val log = FeedLog(key, null)
            log.startAfter(pendingFloors.floorFor(key))
            editor.importPrefix(log, history)
            current.log?.copyPendingTo(log, FeedEpoch(epoch), history.flatMap(::messageIds).toSet())
            editor.enforceBounds(log)
            log.file = files.fileFor(key)
            if (!files.publishNew(log)) throw IOException("Feed journal publication unavailable")
            logs[key] = log
            provisional.remove(key)
            pending.remove(key)
            pendingFiles.fileFor(key)?.let(pendingFiles::deleteCounting)
            afterTurnEnded(Authority.Published)
            return true
        }

        suspend fun subscribePage(key: JournalKey, from: FeedCursor?, limit: Int, allowProvisional: Boolean = true): FeedPage {
            val work = synchronized(lock) { scheduleImport(key, resolve(key)) }
            try {
                val finished = withTimeoutOrNull(historyWaitMs) { work?.await(); true }
                if (finished != true) throw FeedHistoryPending()
            } catch (failure: DefinitiveFeedHistoryFailure) {
                return (if (allowProvisional) provisionalPage(key, from, limit) else null) ?: throw failure
            }
            return publishedPage(key, from, limit)
        }

        private fun provisionalPage(key: JournalKey, from: FeedCursor?, limit: Int): FeedPage? = synchronized(lock) {
            val journal = resolve(key)
            val log = journal.log ?: return null
            if (journal.published) return pager.page(log, from, limit)
            if (log.entries.isEmpty()) return null
            // A provisional cursor must snapshot when the complete history replaces the buffer.
            provisionalPager.page(log, from, limit)
        }

        fun reconcile(log: FeedLog) {
            val buffer = pendingFiles.load(log.key, NO_SEQ) ?: return
            val known = log.entries.groupingBy(FeedEntry::identity).eachCount().toMutableMap()
            val ids = log.entries.mapNotNull { it.payload }.flatMap(::messageIds).toSet()
            val missing = buffer.entries.filter { entry ->
                val count = known[entry.identity()] ?: 0
                known[entry.identity()] = count - 1
                count <= 0 && entry.identityIds().none(ids::contains)
            }
            if (missing.isNotEmpty()) {
                missing.forEach { log.add(FeedEntry(FeedEpoch(epoch), log.nextSeq(), it.draft, it.bytes)) }
                buffer.turns.forEach { (turn, state) -> log.turns.putIfAbsent(turn, state) }
                files.rewrite(log)
            }
            if (!log.degraded) pendingFiles.fileFor(log.key)?.let(pendingFiles::deleteCounting)
        }

    }

    private inner class JournalWriter(private val key: JournalKey, private val turn: JournalTurn) : TurnJournalWriter {
        private var opened = false
        private val reply by lazy(LazyThreadSafetyMode.NONE) { JournalReplyPreview(MessageId(turn.value)) }

        /** The turn was closed here: a later detachment note must not reopen it. */
        private var finished = false

        override fun append(deltaJson: String) {
            val delta = parseDelta(deltaJson) ?: return
            val scope = AppServerRuntimeScope(key.agentId.value, key.conversationId.value)
            if (!admitsParentStreamDelta(delta, scope)) return
            guarded("append") {
                val before = synchronized(lock) {
                    val journal = writable(key)
                    val log = checkNotNull(journal.log)
                    val head = log.headSeq.value
                    openLocked(journal, log)
                    journal.editor.append(log, turn, delta)
                    observeReply(delta)
                    trimCaches()
                    head.takeIf { journal.published || history.isProvisional(key) }
                }
                if (before != null) onAppended(key, before)
            }
        }

        /**
         * Recording the detachment and finishing the turn are both decided under the store lock, so a turn that finishes
         * first is only flagged, never reopened.
         */
        override fun noteInitiatorMissedTail() = guarded("missed") {
            synchronized(lock) {
                val journal = writable(key)
                val log = checkNotNull(journal.log)
                if (!finished) openLocked(journal, log)
                journal.editor.markMissed(log, turn)
                trimCaches()
            }
        }

        override fun close(terminalObserved: Boolean) = guarded("close") {
            val (before, settled) = synchronized(lock) {
                if (!opened) return@guarded
                val journal = writable(key)
                val log = checkNotNull(journal.log)
                val head = log.headSeq.value
                val firstClose = !finished
                opened = false
                finished = true
                val summary = settledReply(log, firstClose, terminalObserved)
                journal.editor.close(log, turn, TurnEnd(terminalObserved))
                afterTurnEnded(journal.authority)
                head.takeIf { journal.published || history.isProvisional(key) } to summary
            }
            if (before != null) onAppended(key, before)
            settled?.let { onSettledReply?.invoke(key, it) }
        }

        private fun observeReply(delta: JsonObject) {
            if (onSettledReply != null) reply.observe(delta)
        }

        private fun settledReply(log: FeedLog, firstClose: Boolean, terminalObserved: Boolean): SettledJournalReply? {
            if (!firstClose || onSettledReply == null) return null
            val settledTerminal = terminalObserved || log.turns[turn]?.terminalObserved == true
            return if (settledTerminal) reply.settled() else null
        }

        private fun openLocked(journal: Journal, log: FeedLog) {
            if (opened) return
            journal.editor.open(log, turn)
            opened = true
        }
    }

    private fun delivered(key: JournalKey, turn: JournalTurn) = guarded("delivered") {
        synchronized(lock) {
            val journal = resolve(key)
            journal.log?.let { journal.editor.markDelivered(it, turn) }
        }
    }

    private fun writable(key: JournalKey): Journal {
        val current = resolve(key)
        if (current.log != null) return current
        if (settledPrefix != null && floors.floorFor(key) == NO_SEQ) {
            val log = FeedLog(key, pendingFiles.fileFor(key))
            log.startAfter(pendingFloors.floorFor(key))
            pending[key] = log
            return Journal(Authority.Buffered, log)
        }
        val log = FeedLog(key, files.fileFor(key))
        log.startAfter(floors.floorFor(key))
        logs[key] = log
        return Journal(Authority.Published, log)
    }

    private fun loadedLog(key: JournalKey): FeedLog? {
        logs[key]?.let { return it }
        val loaded = files.load(key, floors.floorFor(key)) ?: return null
        history.reconcile(loaded)
        logs[key] = loaded
        // A torn last line is cut off first, so the records recovery appends never join it into one malformed line.
        if (loaded.tornTail) files.rewrite(loaded)
        editor.closeOrphaned(loaded)
        editor.enforceBounds(loaded)
        return loaded
    }

    private fun trimCaches() {
        logs.trim()
        pending.trim()
    }

    private fun afterTurnEnded(authority: Authority) {
        if (authority == Authority.Buffered) {
            pending.dropFiles(pendingFiles.enforceCeiling(pending.runningFiles(), pending::lastUsed, pendingFloors::note))
        } else {
            val keep = logs.runningFiles() + pendingRoot?.let { directory ->
                FeedDirectory.journalFiles(directory).mapNotNull { root?.resolve(it.fileName) }
            }.orEmpty()
            logs.dropFiles(files.enforceCeiling(keep, logs::lastUsed, floors::note))
        }
        trimCaches()
    }
}

private fun FeedEntry.identity(): Triple<JournalTurn, String, JsonObject> = Triple(turn, kind, draft.body.json)

private fun FeedEntry.identityIds(): List<JsonPrimitive> = payload?.let(::messageIds) ?: listOfNotNull(
    pointer?.get(ConversationFeedWire.POINTER_MESSAGE_ID) as? JsonPrimitive,
    pointer?.get("logical_message_id") as? JsonPrimitive,
)

private fun messageIds(message: JsonObject): List<JsonPrimitive> = listOfNotNull(
    message["id"] as? JsonPrimitive, message["logical_message_id"] as? JsonPrimitive,
).filter { !it.contentOrNull.isNullOrBlank() }

private fun normalizePrefix(history: List<JsonObject>): List<JsonObject> {
    val seen = mutableSetOf<JsonPrimitive>()
    return history.mapNotNull { message ->
        val ids = messageIds(message)
        val logical = (message["logical_message_id"] as? JsonPrimitive)?.takeIf { it in ids } ?: ids.firstOrNull()
        if (logical == null || ids.any(seen::contains)) return@mapNotNull null
        seen.addAll(ids)
        JsonObject(message + mapOf("logical_message_id" to logical, "turn_id" to JsonPrimitive("imported-history")))
    }
}

private fun FeedLogEditor.importPrefix(log: FeedLog, messages: List<JsonObject>) {
    if (messages.isEmpty()) return
    val turn = journalTurn("imported-history")
    open(log, turn)
    messages.forEach { append(log, turn, it) }
    close(log, turn, TurnEnd(terminalObserved = true))
}

private fun FeedLog.copyPendingTo(target: FeedLog, epoch: FeedEpoch, settled: Set<JsonPrimitive>) {
    entries.filter { it.identityIds().none(settled::contains) }.forEach {
        target.add(FeedEntry(epoch, target.nextSeq(), it.draft, it.bytes))
    }
    target.turns.putAll(turns)
    target.runningTurns = runningTurns
}

private fun guarded(what: String, block: () -> Unit) {
    try {
        block()
    } catch (expected: IOException) {
        Telemetry.event(TAG, "write.failed", "op" attr what, "class" attr expected::class.simpleName, level = Telemetry.Level.WARN)
    }
}

private fun parseDelta(deltaJson: String): JsonObject? = try {
    Json.parseToJsonElement(deltaJson) as? JsonObject
} catch (expected: IllegalArgumentException) {
    Telemetry.event(TAG, "append.undecodable", "class" attr expected::class.simpleName, level = Telemetry.Level.WARN)
    null
}

private const val TAG = "FeedJournal"

private const val HISTORY_WAIT_MS = 25_000L
private val historyDispatcher = Dispatchers.IO.limitedParallelism(4)
