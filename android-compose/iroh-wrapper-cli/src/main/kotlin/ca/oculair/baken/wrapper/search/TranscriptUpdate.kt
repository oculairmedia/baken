package ca.oculair.baken.wrapper.search

import androidx.sqlite.SQLiteConnection
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

private class Cursor(val pos: Long, val signature: String)

private fun RandomAccessFile.signature(pos: Long): String {
    val bytes = ByteArray(minOf(65536L, pos).toInt())
    seek(pos - bytes.size)
    readFully(bytes)
    return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
}

private fun SQLiteConnection.cursor(path: String, owner: String) =
    prepare("select pos,signature from files where path=? and owner=?").use {
        it.bindText(1, path)
        it.bindText(2, owner)
        if (it.step()) Cursor(it.getLong(0), it.getText(1)) else null
    }

internal fun SqlChatStore.update(db: SQLiteConnection, folder: File, stamp: String) {
    val meta = Json.parseToJsonElement(folder.resolve("conversation.json").readText()) as? JsonObject ?: return db.remove(folder.name)
    val agent = meta.field("agent_id")
    val chat = meta.field("id")
    if (agent == null || chat == null) return db.remove(folder.name)
    if (meta.field("hidden") == "true") return db.remove(folder.name)
    val source = folder.resolve("messages.jsonl")
    val owner = "$agent:$chat"
    val old = db.cursor(folder.name, owner)
    RandomAccessFile(source, "r").use { file ->
        val end = file.length()
        val start = old?.takeIf { end > it.pos && file.signature(it.pos) == it.signature }?.pos ?: 0L
        if (start == 0L) db.remove(folder.name)
        val batch = Batch(db, folder.name, agent, chat)
        source.inputStream().buffered().use { input ->
            input.skipNBytes(start)
            consume(input, batch, file, Window(start, end, stamp))
        }
    }
}

private class Window(var pos: Long, val end: Long, val stamp: String)

private fun SqlChatStore.consume(input: java.io.InputStream, batch: Batch, file: RandomAccessFile, window: Window) {
    val line = java.io.ByteArrayOutputStream()
    var offset = window.pos
    while (offset < window.end) {
        val byte = input.read()
        if (byte < 0) break
        offset++
        if (byte != 10) {
            line.write(byte)
            continue
        }
        batch.accept(line.toString(Charsets.UTF_8))
        line.reset()
        window.pos = offset
        linesRead++
        if (linesRead % 256 == 0L) {
            checkpoint(batch, file, window, "")
            Thread.sleep(2)
        }
    }
    checkpoint(batch, file, window, window.stamp)
}

private fun SqlChatStore.checkpoint(batch: Batch, file: RandomAccessFile, window: Window, stamp: String) {
    val elapsed = batch.flush(stamp, Cursor(window.pos, file.signature(window.pos)))
    longestWrite = maxOf(longestWrite, elapsed)
    afterCommit()
}

private class Batch(val db: SQLiteConnection, val path: String, val agent: String, val chat: String) {
    private val rows = mutableListOf<SearchRow>()

    fun accept(line: String) {
        runCatching { searchRow(line) }.getOrNull()?.let(rows::add)
    }

    fun flush(stamp: String, cursor: Cursor): Long {
        val start = System.nanoTime()
        db.runSql("begin")
        rows.forEach { db.runSql("insert into hits values(?,?,?,?,?,?,?)", it.text, agent, chat, it.id, it.date, it.role, path) }
        db.runSql("insert or replace into files values(?,?,?,?,?)", path, stamp, cursor.pos.toString(), cursor.signature, "$agent:$chat")
        db.runSql("commit")
        rows.clear()
        return System.nanoTime() - start
    }
}
