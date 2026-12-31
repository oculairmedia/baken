package ca.oculair.baken.data.controller.node.iroh.feed

import ca.oculair.baken.data.controller.node.iroh.feed.notice.HolderHistoryText

import ca.oculair.baken.data.controller.node.iroh.holder.HolderLifecycleTurn
import ca.oculair.baken.data.runtime.admitsParentStreamDelta
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope

import ca.oculair.baken.data.controller.node.iroh.InitiatorReplay
import ca.oculair.baken.data.controller.node.iroh.TurnJournal
import ca.oculair.baken.data.controller.node.iroh.TurnJournalWriter
import ca.oculair.baken.data.controller.node.iroh.feed.reply.JournalReplyPreview
import ca.oculair.baken.data.controller.node.iroh.feed.reply.SettledJournalReply
import ca.oculair.baken.data.feed.wire.FeedCursor
import ca.oculair.baken.data.feed.wire.FeedPage
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.IdFormats
import ca.oculair.baken.data.model.MessageId
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import ca.oculair.baken.data.node.carrier.turn.RecordRefusal
import ca.oculair.baken.data.node.carrier.turn.HolderImport
import ca.oculair.baken.data.node.carrier.turn.HolderRecord
import ca.oculair.baken.data.node.carrier.turn.HolderRecordKey
import ca.oculair.baken.data.node.carrier.turn.HolderRecordSink
import java.io.IOException
import java.nio.file.Path
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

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
    private val pager = FeedPager(FeedEpoch(epoch))
    private val logs = FeedLogCache(retention.maxLoadedLogs, floors, editor)

    @Volatile internal var onImportEntriesVisited: (Int) -> Unit = {}

    private val imports = HolderImports()
    internal fun bindHolderLifecycle(endpoint: ca.oculair.baken.data.controller.node.iroh.IrohNodeEndpoint) {
        endpoint.holderEnd = imports::holderEnd
        endpoint.openHolders = imports::openHolders
        onHolderChanged = endpoint::holderChanged
    }

    @Volatile internal var onHolderChanged: (AppServerRuntimeScope) -> Unit = {}

    internal val holderRecordSink: HolderRecordSink get() = imports

    private inner class HolderImports : HolderRecordSink {
        fun openHolders(runtime: AppServerRuntimeScope): List<HolderLifecycleTurn> = synchronized(lock) {
            val key = JournalKey.of(AgentId(runtime.agentId), ConversationId(runtime.conversationId))
            val log = existingLog(key) ?: return@synchronized emptyList()
            log.openHolderTurns()
        }

        internal fun holderEnd(runtime: AppServerRuntimeScope, turn: String): Boolean? = synchronized(lock) {
            val key = JournalKey.of(AgentId(runtime.agentId), ConversationId(runtime.conversationId))
            existingLog(key)?.turns?.get(journalTurn(turn))?.takeIf { it.closed }?.terminalObserved
        }

        private val importEditor = FeedLogEditor(FeedLogFiles(null, 0), retention, FeedEpoch(epoch))

        override fun notice(key: HolderRecordKey, peer: String, device: String): Boolean {
            val agent = key.agent
            val requested = key.feedKey()
            val fallback = JournalKey.of(agent, ConversationId(IdFormats.DEFAULT_CONVERSATION_ID))
            val feed = synchronized(lock) {
                requested.takeIf { it.agentId == agent && existingLog(it) != null }
                    ?: fallback
            }
            val turn = requested.noticeTurn(peer)
            val previous = requested.previousNotices(key, peer)
            val head = try {
                synchronized(lock) {
                    val saved = listOfNotNull(existingLog(fallback), existingLog(feed)).firstOrNull { log ->
                        previous.any { log.turns[it]?.closed == true }
                    }
                    val live = saved ?: logFor(feed)
                    if (live.file == null || live.degraded) return false
                    if (saved != null) {
                        files.checkedImports.syncImport(live)
                        return true
                    }
                    val stage = live.stageImport()
                    val fields = mapOf("message_type" to "assistant_message", "logical_message_id" to turn.value,
                        "text" to HolderHistoryText().text("notice", device))
                    importEditor.open(stage, turn)
                    importEditor.append(stage, turn, JsonObject(fields.mapValues { kotlinx.serialization.json.JsonPrimitive(it.value) }))
                    importEditor.close(stage, turn, TurnEnd(true))
                    val previous = live.headSeq.value
                    files.checkedImports.commitImport(live, stage)
                    previous
                }
            } catch (_: IOException) {
                return false
            }
            onAppended(feed, head)
            return true
        }

        override fun watermark(key: HolderRecordKey): Long = synchronized(lock) {
            loadedLog(key.feedKey())?.holderMarks?.get(key.source()) ?: 0
        }

        override fun import(key: HolderRecordKey, records: List<HolderRecord>): HolderImport {
            val feed = key.feedKey()
            if (feed.agentId != key.agent) return HolderImport.Rejected(records.firstOrNull()?.seq ?: 0, RecordRefusal.FOREIGN)
            var before: Long? = null
            val result = try {
                synchronized(lock) { importLocked(feed, key, records) { before = it } }
            } catch (_: IOException) {
                HolderImport.Unavailable
            } catch (_: IllegalArgumentException) {
                HolderImport.Rejected(records.firstOrNull()?.seq ?: 0, RecordRefusal.BAD_BATCH)
            }
            before?.let {
                onAppended(feed, it)
                onHolderChanged(AppServerRuntimeScope(feed.agentId.value, feed.conversationId.value))
            }
            return result
        }

        private fun importLocked(
            feed: JournalKey, key: HolderRecordKey, records: List<HolderRecord>, appended: (Long) -> Unit,
        ): HolderImport {
            val live = logFor(feed)
            if (live.file == null || live.degraded) return HolderImport.Unavailable
            val source = key.source()
            live.rejectStale(key.epoch, records)?.let { return it }
            val (stage, result, sparse) = planImport(live, key, records)
            persistPlannedImport(live, stage, key.epoch, sparse)?.let(appended)
            if ((live.holderMarks[source] ?: 0) > 0 && result !is HolderImport.Gap) files.checkedImports.syncImport(live)
            afterTurnEnded()
            return result
        }

        private fun persistPlannedImport(live: FeedLog, stage: FeedLog, epoch: ULong, sparse: Boolean): Long? {
            if (live.holderMarks == stage.holderMarks) return null
            stage.pruneHolderMarks(epoch)
            val head = live.headSeq.value
            if (sparse) files.checkedImports.commitTail(live, stage) else files.checkedImports.commitImport(live, stage)
            return head.takeIf { live.headSeq.value != it }
        }

        private fun planImport(live: FeedLog, key: HolderRecordKey, records: List<HolderRecord>): Triple<FeedLog, HolderImport, Boolean> {
            val source = key.source()
            val tail = live.stageTail(records.mapTo(HashSet()) { journalTurn(it.turn.value) })
            onImportEntriesVisited(tail.entries.size)
            val planned = applyHolderRecords(importEditor, tail, source, records)
            val sparse = fitsTail(live, tail, key)
            val stage = if (sparse) tail else live.stageImport().also { onImportEntriesVisited(it.entries.size) }
            val result = if (sparse) planned else applyHolderRecords(importEditor, stage, source, records)
            return Triple(stage, result, sparse)
        }

        private fun fitsTail(live: FeedLog, tail: FeedLog, key: HolderRecordKey): Boolean {
            if (live.newestHolderEpoch() != key.epoch || tail.baseSeq != live.baseSeq) return false
            val oldTail = live.tail() ?: return false
            val commonTail = tail.entries.firstOrNull()?.seq == oldTail.seq
            val retained = if (commonTail) live.bytes else live.bytes - oldTail.bytes
            val bytes = retained + tail.bytes - if (commonTail) oldTail.bytes else NO_BYTES
            val entries = live.entries.size + tail.entries.size - 1
            return bytes.value <= retention.maxBytesPerConversation && entries <= retention.maxEntriesPerConversation &&
                live.fileBytes.value < bytes.value + 1024 * 1024
        }
    }

    override fun openTurn(agent: AgentId, conversation: ConversationId, turn: String): TurnJournalWriter =
        JournalWriter(JournalKey.of(agent, conversation), journalTurn(turn))

    override fun knowsTurn(agent: AgentId, conversation: ConversationId, turn: String): Boolean = synchronized(lock) {
        existingLog(JournalKey.of(agent, conversation))?.turns?.get(journalTurn(turn))?.opened == true
    }

    override fun replayForInitiator(agent: AgentId, conversation: ConversationId, turn: String): InitiatorReplay? {
        return synchronized(lock) {
            val key = JournalKey.of(agent, conversation)
            val turnId = journalTurn(turn)
            val log = existingLog(key) ?: return null
            val state = log.turns[turnId]?.takeIf { it.closed } ?: return null
            if (!state.initiatorMissed || state.delivered) return null
            val own = log.entries.filter { it.turn == turnId }
            val skipped = own.count { it.pointer != null }
            if (skipped > 0) Telemetry.event(TAG, "replay.pointer_skipped", "count" attr skipped)
            // The user echo is the initiator's own prompt, which it re-owns; replaying it would only restate it.
            val replayed = own.filter { it.isStreamDelta && !it.isUserEcho }
            InitiatorReplay(replayed.map { it.payload.toString() }, state.terminalObserved) { delivered(key, turnId) }
        }
    }

    /**
     * The agent the journal recorded as owning [conversation], or null when it holds nothing for it. The bare default
     * conversation belongs to every agent, so it has no recorded owner: its reader must name one.
     */
    override fun ownerOf(conversation: ConversationId): AgentId? = synchronized(lock) {
        if (conversation.value == IdFormats.DEFAULT_CONVERSATION_ID) return null
        logs.keys().firstOrNull { it.conversationId == conversation }?.agentId ?: root?.let { feedOwnerOnDisk(it, conversation) }
    }

    /**
     * One page of [key]'s journal for a viewer whose last applied position is [from] (null: it has none). A page is a
     * `replay` of what follows the cursor, or a `snapshot` starting the retained journal over when the cursor is absent,
     * from another epoch, behind the compaction horizon or beyond the head.
     */
    fun page(key: JournalKey, from: FeedCursor?, limit: Int): FeedPage = synchronized(lock) {
        pager.page(existingLog(key), from, limit)
    }

    /** The page of a conversation the journal knows nothing of: a snapshot of nothing at the host's epoch. */
    fun emptyPage(from: FeedCursor?): FeedPage = pager.page(null, from, 1)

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
                    val current = heldLog()
                    if (current.holderMarks.isNotEmpty() && current.hasEcho(delta, turn)) return@guarded
                    val head = current.headSeq.value
                    val log = openLocked()
                    editor.append(log, turn, delta)
                    observeReply(delta)
                    logs.touch(log)
                    logs.trim()
                    head
                }
                onAppended(key, before)
            }
        }

        /**
         * Recording the detachment and finishing the turn are both decided under the store lock, so a turn that finishes
         * first is only flagged, never reopened.
         */
        override fun noteInitiatorMissedTail() = guarded("missed") {
            synchronized(lock) {
                val log = if (finished) logFor(key) else openLocked()
                editor.markMissed(log, turn)
                logs.trim()
            }
        }

        override fun close(terminalObserved: Boolean) = guarded("close") {
            val (before, settled) = synchronized(lock) {
                if (!opened) return@guarded
                val log = heldLog()
                val head = log.headSeq.value
                val firstClose = !finished
                opened = false
                finished = true
                val summary = settledReply(log, firstClose, terminalObserved)
                editor.close(log, turn, TurnEnd(terminalObserved))
                afterTurnEnded()
                head to summary
            }
            onAppended(key, before)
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

        /** A running turn pins the writer's log in the cache. */
        private var held: FeedLog? = null

        private fun heldLog(): FeedLog = held ?: logFor(key).also { held = it }

        /** Opens the turn on its log (loading it without trimming), so a loaded log is pinned before anything can evict it. */
        private fun openLocked(): FeedLog {
            val log = heldLog()
            if (!opened) {
                editor.open(log, turn)
                opened = true
            }
            logs.touch(log)
            return log
        }
    }

    private fun delivered(key: JournalKey, turn: JournalTurn) = guarded("delivered") {
        synchronized(lock) { existingLog(key)?.let { editor.markDelivered(it, turn) } }
    }

    /** The log of [key], created when the journal holds none; a created one starts after any seq an earlier generation issued. */
    private fun logFor(key: JournalKey): FeedLog = loadedLog(key) ?: FeedLog(key, files.fileFor(key)).also {
        it.startAfter(floors.floorFor(key))
        logs[key] = it
    }

    /** The log of [key]: in memory, else read from its file (a turn the last start left running is closed); null when there is none. */
    private fun existingLog(key: JournalKey): FeedLog? = loadedLog(key)?.also { logs.trim() }

    /**
     * [existingLog] without the trim: the writer path loads a log, opens its turn (which pins it) and only then trims, so a
     * log it is about to write to can never be evicted from under it. A journal file that stops short of the floor memory
     * already issued (a degraded journal whose later entries lived only in memory) is not trusted: the conversation starts
     * after the floor.
     */
    private fun loadedLog(key: JournalKey): FeedLog? {
        logs[key]?.let { return it }
        val loaded = files.load(key, floors.floorFor(key)) ?: return null
        logs[key] = loaded
        // A torn last line is cut off first, so the records recovery appends never join it into one malformed line.
        if (loaded.tornTail) files.rewrite(loaded)
        editor.closeOrphaned(loaded)
        editor.enforceBounds(loaded)
        return loaded
    }

    private fun afterTurnEnded() {
        val deleted = files.enforceCeiling(logs.runningFiles(), logs::lastUsed) { key, head -> floors.note(key, head) }
        logs.dropFiles(deleted)
        logs.trim()
    }
}

private const val TAG = "FeedJournal"

private fun HolderRecordKey.feedKey() = JournalKey.of(agent, conversation)
private fun HolderRecordKey.source() = "${epoch}:${conversation.value}"

private fun parseDelta(deltaJson: String): JsonObject? = try {
    Json.parseToJsonElement(deltaJson) as? JsonObject
} catch (expected: IllegalArgumentException) {
    Telemetry.event(TAG, "append.undecodable", "class" attr expected::class.simpleName, level = Telemetry.Level.WARN)
    null
}

private fun guarded(what: String, block: () -> Unit) {
    try {
        block()
    } catch (expected: IOException) {
        Telemetry.event(TAG, "write.failed", "op" attr what, "class" attr expected::class.simpleName, level = Telemetry.Level.WARN)
    }
}
