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
            dir.resolve("messages.jsonl").writeText("""{"id":"$id","role":"user","content":"sample"}""")
        }
        val params = JsonObject(mapOf("query" to JsonPrimitive("sample"), "limit" to JsonPrimitive(1)))
        fun hits(offset: Int) = store.search(JsonObject(params + ("offset" to JsonPrimitive(offset))), setOf("b"), null)["hits"]!!.jsonArray
        store.refresh(chats)
        check(hits(0).single().toString().contains("\"b\""))
        check(hits(1).isEmpty())
        chats.resolve("b/messages.jsonl").writeText("""{"role":"assistant","id":"b","content":"edited"}""")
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
}
