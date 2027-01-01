package ca.oculair.baken.wrapper.search

import androidx.sqlite.SQLiteConnection
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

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
    val meta = Json.parseToJsonElement(folder.resolve("conversation.json").readText()).jsonObject
    val agent = meta.field("agent_id")
    val chat = meta.field("id")
    if (agent == null || chat == null || meta.field("hidden") == "true") return db.remove(folder.name)
    val source = folder.resolve("messages.jsonl")
    val owner = "$agent:$chat"
    val old = db.cursor(folder.name, owner)
    RandomAccessFile(source, "r").use { file ->
        val end = file.length()
        val start = old?.takeIf { end > it.pos && file.signature(it.pos) == it.signature }?.pos ?: 0L
        if (start == 0L) db.remove(folder.name)
        file.seek(start)
        val input = java.io.FileInputStream(file.fd).bufferedReader()
        val batch = Batch(db, folder.name, agent, chat)
        var pos = start
        while (pos < end) {
            val line = input.readLine() ?: break
            linesRead++
            pos += line.toByteArray().size + 1L
            batch.accept(line)
            if (linesRead % 256 == 0L) {
                longestWrite = maxOf(longestWrite, batch.flush())
                Thread.sleep(2)
            }
        }
        longestWrite = maxOf(longestWrite, batch.flush())
        val signature = if (pos == end) file.signature(end) else ""
        db.runSql("insert or replace into files values(?,?,?,?,?)", folder.name, stamp, end.toString(), signature, owner)
    }
}

private class Batch(val db: SQLiteConnection, val path: String, val agent: String, val chat: String) {
    private val rows = mutableListOf<SearchRow>()

    fun accept(line: String) {
        runCatching { searchRow(line) }.getOrNull()?.let(rows::add)
    }

    fun flush(): Long {
        if (rows.isEmpty()) return 0L
        val start = System.nanoTime()
        db.runSql("begin")
        rows.forEach { db.runSql("insert into hits values(?,?,?,?,?,?,?)", it.text, agent, chat, it.id, it.date, it.role, path) }
        db.runSql("commit")
        rows.clear()
        return System.nanoTime() - start
    }
}
