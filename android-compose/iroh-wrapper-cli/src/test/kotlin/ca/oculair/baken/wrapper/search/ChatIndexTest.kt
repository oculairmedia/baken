package ca.oculair.baken.wrapper.search

import java.io.File
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ChatIndexTest {
    @Test
    fun scopeBeforePagingAndReplacement(@TempDir root: File) {
        val chats = root.resolve("chats")
        val store = SqlChatStore(root.resolve("data"))
        for (id in listOf("a", "b", "c")) {
            val dir = chats.resolve(id).apply { mkdirs() }
            dir.resolve("conversation.json").writeText("""{"agent_id":"$id","id":"$id"}""")
            dir.resolve("messages.jsonl").writeText("""{"id":"$id","role":"user","content":"sample"}""" + "\n")
        }
        val params = JsonObject(mapOf("query" to JsonPrimitive("sample"), "limit" to JsonPrimitive(1)))
        fun hits(offset: Int) = store.search(JsonObject(params + ("offset" to JsonPrimitive(offset))), setOf("b"), null)["hits"]!!.jsonArray
        store.refresh(chats)
        check(hits(0).single().toString().contains("\"b\""))
        check(hits(1).isEmpty())
        check(store.search(params, null, setOf("c"))["hits"]!!.jsonArray.single().toString().contains("\"c\""))
        check(store.search(params, setOf("b"), setOf("a"))["hits"]!!.jsonArray.isEmpty())
        chats.resolve("b/messages.jsonl").writeText("""{"role":"assistant","id":"b","content":"edited"}""" + "\n")
        store.refresh(chats)
        check(hits(0).isEmpty())
        chats.deleteRecursively()
        store.refresh(chats)
        check(store.search(params, null, null)["hits"]!!.jsonArray.isEmpty())
    }

    @Test
    fun excludesCredentialsAndNotices() {
        for (value in listOf("password=planted", "sk-123456789abcdef", "<system-reminder>This message is from agent X</system-reminder>")) {
            check(searchRow("""{"id":"x","role":"user","content":"$value"}""") == null)
        }
    }

    @Test
    fun keepsContext(@TempDir root: File) {
        val dir = root.resolve("chats/c").apply { mkdirs() }
        dir.resolve("conversation.json").writeText("""{"agent_id":"a","id":"c"}""")
        val token = "Qx3z".repeat(12)
        val keep = "/tmp/folder/a1/path/to/another/long/filename 01234567-abcd-abcd-abcd-012345678901 " +
            "${"ab12".repeat(10)} ${"ab12".repeat(16)}"
        val file = dir.resolve("messages.jsonl")
        file.writeText("""{"id":"x","role":"user","content":"sample $keep $token"}""" + "\n")
        val data = root.resolve("data")
        val store = SqlChatStore(data)
        store.refresh(dir.parentFile)
        val query = JsonObject(mapOf("query" to JsonPrimitive("sample")))
        val hits = store.search(query, null, null).toString()
        check(keep in hits && token !in hits)
        file.appendText("""{"id":"y","role":"assistant","content":"sample"}""" + "\n")
        store.refresh(dir.parentFile)
        check(store.linesRead == 1L)
        check(store.search(query, null, null)["hits"]!!.jsonArray.size == 2)
        check(data.listFiles()!!.none { token in it.readText(Charsets.ISO_8859_1) })
    }

    @Test
    fun isolatesFailures() {
        val guard = IndexHealth()
        val errors = listOf(IllegalArgumentException(), SecurityException(), UnsatisfiedLinkError())
        for (failure in errors) {
            val previous = guard.waitMillis
            guard.attempt { throw failure }
            check(!guard.available && guard.waitMillis > previous)
        }
        guard.attempt { Unit }
        check(guard.available)
    }

    @Test
    fun resumeAfterCommit(@TempDir root: File) {
        val dir = root.resolve("chats/c").apply { mkdirs() }
        dir.resolve("conversation.json").writeText("""{"agent_id":"a","id":"c"}""")
        val bad = root.resolve("chats/bad").apply { mkdirs() }
        bad.resolve("messages.jsonl").writeText("\n")
        bad.resolve("conversation.json").writeText("{")
        val file = dir.resolve("messages.jsonl")
        val line = """{"id":"x","role":"user","content":"sample"}"""
        file.writeText("$line\n$line")
        val data = root.resolve("data")
        val store = SqlChatStore(data)
        store.refresh(dir.parentFile)
        val query = JsonObject(mapOf("query" to JsonPrimitive("sample")))
        check(store.search(query, null, null)["hits"]!!.jsonArray.size == 1)
        file.appendText("\n" + "${line.replace("x", "y")}\n".repeat(256))
        store.afterCommit = { error("stop") }
        check(runCatching { store.refresh(dir.parentFile) }.isFailure)
        val resumed = SqlChatStore(data)
        resumed.refresh(dir.parentFile)
        check(resumed.linesRead == 1L)
        val last = JsonObject(query + ("offset" to JsonPrimitive(257)))
        check(resumed.search(last, null, null)["hits"]!!.jsonArray.size == 1)
    }
}
