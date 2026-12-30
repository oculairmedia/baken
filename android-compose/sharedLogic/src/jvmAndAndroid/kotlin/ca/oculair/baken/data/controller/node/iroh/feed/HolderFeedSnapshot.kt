package ca.oculair.baken.data.controller.node.iroh.feed

import ca.oculair.baken.data.controller.node.iroh.feed.FeedLineParser.number
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun FeedLog.stageImport(): FeedLog = FeedLog(key, null).also { stage ->
    publishTo(stage)
    entries.forEachIndexed { index, entry ->
        stage.entries[index] = FeedEntry(entry.epoch, entry.seq, entry.draft, entry.bytes).also {
            it.persisted = entry.persisted
            it.supersedes = entry.supersedes
        }
    }
}

internal fun FeedLog.publishTo(target: FeedLog) {
    target.echoIds.clear()
    target.echoIds.putAll(echoIds)
    target.entries.clear()
    target.entries.addAll(entries)
    target.bytes = bytes
    target.baseSeq = baseSeq
    target.headSeq = headSeq
    target.runningTurns = runningTurns
    target.supersedeRun = supersedeRun
    target.turns.clear()
    turns.forEach { (turn, state) -> target.turns[turn] = state.duplicate() }
    target.holderMarks.clear()
    target.holderMarks.putAll(holderMarks)
    target.holderTurns.clear()
    target.holderTurns.addAll(holderTurns)
}

internal fun holderBatchLine(live: FeedLog, staged: FeedLog): String = buildJsonObject {
    val pending = live.tail()?.takeUnless { it.persisted }?.seq
    val added = staged.entries.filter { it.seq > live.headSeq || it.seq == pending }
    put("holder_batch", JsonArray(added.map { entry ->
        val supersedes = entry.supersedes ?: live.tail()?.takeIf { entry.draft.replaces(it) }?.seq
        checkNotNull(FeedLineParser.parseObject(FeedLogCodec.entry(entry, supersedes)))
    }))
    put("marks", buildJsonObject {
        staged.holderMarks.filter { (key, mark) -> live.holderMarks[key] != mark }.forEach { (key, mark) -> put(key, mark) }
    })
    put("open", buildJsonObject { staged.holderTurns.forEach { put(it.value, true) } })
}.toString()

internal fun readHolderBatch(log: FeedLog, line: String, apply: (FeedLine) -> Unit): Boolean {
    if (!line.startsWith("{\"holder_batch\":")) return false
    val body = FeedLineParser.parseObject(line) ?: throw FeedLogCorrupt("invalid holder batch")
    val entries = body["holder_batch"] as? JsonArray ?: throw FeedLogCorrupt("invalid holder entries")
    val marks = body.holderObject("marks", "invalid holder marks")
    val open = body.holderObject("open", "invalid holder turns")
    entries.forEach { apply(FeedLineParser.parse(it.toString())) }
    log.restoreHolderBatch(marks, open)
    return true
}

private fun JsonObject.holderObject(field: String, error: String): JsonObject =
    this[field] as? JsonObject ?: throw FeedLogCorrupt(error)

private fun FeedLog.restoreHolderBatch(marks: JsonObject, open: JsonObject) {
    marks.keys.forEach { key -> holderMarks[key] = marks.number(key) ?: throw FeedLogCorrupt("invalid holder mark") }
    holderTurns.clear()
    open.keys.forEach { id ->
        val turn = journalTurn(id)
        holderTurns.add(turn)
        turns.getOrPut(turn) { FeedTurn() }.opened = true
    }
}

internal fun FeedLog.newestHolderEpoch(): ULong? = holderMarks.keys.mapNotNull(::holderEpoch).maxOrNull()

internal fun FeedLog.pruneHolderMarks(epoch: ULong) {
    if (holderTurns.isNotEmpty()) return
    holderMarks.keys.removeAll { key -> holderEpoch(key)?.let { it < epoch } == true }
}

private fun holderEpoch(source: String) = source.substringBefore(':').toULongOrNull()

internal fun FeedLog.stageTail(touched: Set<JournalTurn>): FeedLog = FeedLog(key, null).also { stage ->
    stage.fallbackEchoIds = echoIds
    stage.baseSeq = baseSeq
    stage.headSeq = headSeq
    stage.runningTurns = runningTurns
    stage.holderMarks.putAll(holderMarks)
    stage.holderTurns.addAll(holderTurns)
    touched.forEach { turn -> turns[turn]?.let { stage.turns[turn] = it.duplicate() } }
    tail()?.let { old ->
        stage.add(FeedEntry(old.epoch, old.seq, old.draft, old.bytes).also {
            it.persisted = old.persisted
            it.supersedes = old.supersedes
        })
    }
}

internal fun FeedLog.publishTail(stage: FeedLog) {
    val previous = tail()
    var added = stage.entries.asSequence()
    if (previous != null && stage.entries.isNotEmpty()) {
        val first = stage.entries.first()
        if (previous.seq != first.seq && first.draft.replaces(previous)) {
            replaceTail(first)
            added = added.drop(1)
        } else if (previous.seq == first.seq) {
            previous.persisted = true
            added = added.drop(1)
        }
    }
    added.forEach(::add)
    stage.entries.forEach { it.persisted = true }
    headSeq = stage.headSeq
    runningTurns = stage.runningTurns
    turns.putAll(stage.turns)
    holderMarks.putAll(stage.holderMarks)
    holderTurns.clear()
    holderTurns.addAll(stage.holderTurns)
}
