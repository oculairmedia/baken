package ca.oculair.baken.wrapper.search

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

internal interface ChatStore {
    fun refresh(chats: File)
    fun search(params: JsonObject, agents: Set<String>?, chats: Set<String>?): JsonObject
}

internal class SqlChatStore(private val directory: File) : ChatStore {
    private val file = directory.resolve("search.db")
    @Volatile private var ready = false
    @Volatile private var complete = false

    override fun refresh(chats: File) {
        if (!file.exists()) ready = false
        if (!ready) initialize()
        connect().use { db ->
            val old = db.revisions().toMutableMap()
            chats.listFiles().orEmpty().forEach { folder ->
                if (Thread.interrupted()) throw InterruptedException()
                val revision = revision(folder) ?: return@forEach
                if (old.remove(folder.name) != revision) db.replace(folder, revision)
            }
            old.keys.forEach { db.remove(it) }
            complete = true
        }
    }

    private fun connect() = BundledSQLiteDriver().open(file.absolutePath)

    private fun initialize() {
        complete = false
        directory.mkdirs()
        directory.protect("rwx------")
        file.createNewFile()
        file.protect("rw-------")
        connect().use { db ->
            db.runSql("pragma journal_mode=wal")
            db.runSql("create table if not exists files(path text primary key,revision text)")
            db.runSql("create virtual table if not exists hits using fts5(body, agent unindexed, chat unindexed," +
                " mid unindexed, date unindexed, role unindexed, path unindexed)")
            db.runSql("create index if not exists paths on hits_content(c6)")
            db.prepare("pragma user_version").use { check(it.step() && it.getLong(0) in 0L..1L) }
            db.runSql("pragma user_version=1")
            db.runSql("insert into hits(hits) values('integrity-check')")
        }
        ready = true
    }

    fun discard() {
        ready = false
        complete = false
        listOf("", "-wal", "-shm").forEach { directory.resolve(file.name + it).delete() }
    }

    override fun search(params: JsonObject, agents: Set<String>?, chats: Set<String>?): JsonObject = buildJsonObject {
        put("building", !complete || !file.exists())
        val filter = SearchFilter(params, agents, chats)
        put("hits", buildJsonArray {
            if (ready && file.exists() && filter.words.isNotEmpty()) connect().use { db ->
                db.prepare(filter.sql).use { q ->
                    filter.args.forEachIndexed { i, value -> q.bindText(i + 1, value) }
                    while (q.step()) add(buildJsonObject {
                        fields.forEachIndexed { i, key -> put(key, q.getText(i).take(320)) }
                    })
                }
            }
        })
    }
}

private val fields = listOf("agent_id", "conversation_id", "message_id", "date", "role", "snippet")

private class SearchFilter(params: JsonObject, agents: Set<String>?, chats: Set<String>?) {
    val words = Regex("[\\p{L}\\p{N}]+").findAll(params.field("query").orEmpty().take(512))
        .take(20).joinToString(" AND ") { "\"${it.value}\"*" }
    val args = mutableListOf(words)
    private val limit = (params.field("limit")?.toIntOrNull() ?: 20).coerceIn(1, 100)
    private val offset = (params.field("offset")?.toIntOrNull() ?: 0).coerceAtLeast(0)
    val sql = "select agent,chat,mid,date,role,snippet(hits,0,'','','...',24) from hits where hits match ?" +
        restrict("agent", agents) + restrict("chat", chats) + restrict("agent", params.field("agent_id")?.let { setOf(it) }) +
        restrict("role", params.field("roles")?.split(',')?.toSet()) + " order by rank,rowid limit $limit offset $offset"

    private fun restrict(column: String, values: Set<String>?): String {
        if (values == null) return ""
        args.addAll(values)
        return " and $column in (${values.joinToString { "?" }})"
    }
}

private fun File.protect(mode: String) {
    require(!Files.isSymbolicLink(toPath()))
    if (File.separatorChar == '/') Files.setPosixFilePermissions(toPath(), PosixFilePermissions.fromString(mode))
}

private fun revision(folder: File): String? {
    val files = listOf(folder.resolve("conversation.json"), folder.resolve("messages.jsonl"))
    if (Files.isSymbolicLink(folder.toPath()) || files.any { !it.isFile || Files.isSymbolicLink(it.toPath()) }) return null
    return files.joinToString { "${it.length()}:${Files.getLastModifiedTime(it.toPath())}" }
}

private fun SQLiteConnection.runSql(sql: String, vararg args: String) = prepare(sql).use { statement ->
    args.forEachIndexed { i, arg -> statement.bindText(i + 1, arg) }
    statement.step()
}

private fun SQLiteConnection.revisions() = prepare("select path,revision from files").use { q ->
    buildMap { while (q.step()) put(q.getText(0), q.getText(1)) }
}

private fun SQLiteConnection.remove(path: String) {
    runSql("delete from hits where rowid in (select id from hits_content where c6=?)", path)
    runSql("delete from files where path=?", path)
}

private fun SQLiteConnection.replace(folder: File, stamp: String) {
    runSql("begin")
    remove(folder.name)
    val meta = runCatching { Json.parseToJsonElement(folder.resolve("conversation.json").readText()).jsonObject }.getOrNull()
    if (meta != null && meta.field("hidden") != "true") index(folder, meta)
    if (meta != null) runSql("insert into files values(?,?)", folder.name, stamp)
    runSql("commit")
    Thread.sleep(2)
}

private fun SQLiteConnection.index(folder: File, meta: JsonObject) {
    val agent = meta.field("agent_id") ?: return
    val chat = meta.field("id") ?: return
    folder.resolve("messages.jsonl").forEachLine { line ->
        val row = runCatching { searchRow(line) }.getOrNull() ?: return@forEachLine
        runSql("insert into hits values(?,?,?,?,?,?,?)", row.text, agent, chat, row.id, row.date, row.role, folder.name)
    }
}
