package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MessageGetPagingTest {
    @BeforeTest
    fun setPageLimit() {
        ConversationAdminHandlers.messageGetPageLimitForTest = 3
    }

    @AfterTest
    fun clearPageLimit() {
        ConversationAdminHandlers.messageGetPageLimitForTest = null
    }

    private class PagingClient(
        private val pages: Map<String?, JsonArray>,
    ) : AppServerClient {
        override val events: Flow<AppServerReceivedFrame> = MutableSharedFlow()
        val beforeCursors = mutableListOf<String?>()

        override suspend fun runtimeStart(command: AppServerCommand.RuntimeStart) = error("unused")
        override suspend fun input(command: AppServerCommand.Input) = error("unused")
        override suspend fun sync(command: AppServerCommand.Sync) = error("unused")
        override suspend fun abort(command: AppServerCommand.AbortMessage) = error("unused")
        override suspend fun adminRpc(command: AppServerCommand.AdminRpc) = error("unused")
        override suspend fun sendExternalToolResponse(command: AppServerCommand.ExternalToolCallResponse) = error("unused")
        override suspend fun conversationMessagesList(command: AppServerCommand.ConversationMessagesList) =
            AppServerInboundFrame.ConversationMessagesListResponse(
                command.requestId,
                true,
                pages[beforeCursor(command.query)] ?: JsonArray(emptyList()),
            ).also { beforeCursors += beforeCursor(command.query) }

        private fun beforeCursor(query: JsonObject?): String? =
            query?.get("before")?.jsonPrimitive?.contentOrNull
    }

    private fun page(vararg ids: String): JsonArray = buildJsonArray {
        ids.forEach { id ->
            add(
                buildJsonObject {
                    put("id", id)
                    put("message_type", "user_message")
                    put("content", id)
                },
            )
        }
    }

    @Test
    fun listKeepsEveryImageRowAndGetReadsOnlyTarget() = runTest {
        val pointer = buildJsonObject {
            put("id", "target")
            put("message_type", "user_message")
            put("content", buildJsonArray {
                add(buildJsonObject {
                    put("type", "image")
                    put("lcp_image", buildJsonObject {
                        put("bytes", 2775000)
                        put("part_index", 0)
                        put("message_id", "target")
                    })
                })
            })
        }
        val data = "A".repeat(3_700_000)
        val full = buildJsonObject { put("id", "target"); put("content", data) }
        val client = PagingClient(mapOf(null to JsonArray(page("first") + pointer), "first" to JsonArray(listOf(full))))
        val router = AdminRpcRouter()
        ConversationAdminHandlers.register(router, tiers = NativeReadTiers(nativeClient = client))
        val params = buildJsonObject { put("conversation_id", "conv-1"); put("message_id", "target") }
        val listed = router.dispatch(requestId = "list", method = "message.list", params = params)
        assertTrue(listed.contains("first") && listed.contains("target") && listed.contains("too_large"))
        val result = router.dispatch(requestId = "get", method = "message.get", params = params)
        assertTrue(result.contains(data))
        // The list asks for the picture itself (it makes the preview), then the get walks the pages to its message.
        assertEquals(listOf(null, "first", null, "first"), client.beforeCursors)
    }

    @Test
    fun inlinePageAndPointerPageAreEqualIncludingToolImages() = runTest {
        val bytes = "A".repeat(40_000)
        for (field in listOf("content", "tool_return")) {
            fun row(image: String) = buildJsonObject {
                put("id", "target")
                put("message_type", if (field == "content") "user_message" else "tool_return_message")
                put(field, Json.parseToJsonElement("""[{"type":"text","text":"hi"},$image]"""))
            }
            val full = row("""{"type":"image","source":{"type":"base64","data":"$bytes"}}""")
            val pointer = row("""{"type":"image","lcp_image":{"message_id":"target","part_index":1,"bytes":30000}}""")
            suspend fun list(target: JsonObject): String {
                val pages = mapOf(null to JsonArray(page("first") + target), "first" to JsonArray(listOf(full)))
                val router = AdminRpcRouter()
                ConversationAdminHandlers.register(router, tiers = NativeReadTiers(nativeClient = PagingClient(pages)))
                val params = buildJsonObject { put("conversation_id", "conv-1") }
                return router.dispatch(requestId = "page", method = "message.list", params = params)
            }
            val restored = list(pointer)
            assertTrue(restored.contains(bytes))
            assertEquals(list(full), restored)
        }
    }

    @Test
    fun syntheticHistoryRestoresLargeLocalPicture() = runTest {
        val root = java.nio.file.Files.createTempDirectory("image-history").toFile()
        try {
            val key = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("conversation:inbox".toByteArray())
            val dir = java.io.File(root, "conversations/$key").apply { mkdirs() }
            java.io.File(dir, "conversation.json").writeText("""{"id":"inbox","agent_id":"recipient"}""")
            java.io.File(dir, "messages.jsonl").bufferedWriter().use { writer ->
                repeat(650) { index ->
                    val length = imageLength(index)
                    val image = if (length > 0) """,{"type":"image","data":"${"A".repeat(length)}"}""" else ""
                    writer.appendLine("""{"id":"m$index","role":"user","content":[{"type":"text","text":"hi"}$image]}""")
                }
            }
            val store = LocalBackendAdminStore(root)
            for (anchor in listOf(649, 528, 329)) assertTrue(measureHistoryPage(store, anchor).contains("m$anchor"))
            var read = 0L
            store.countImageBytes = { read += it }
            val page = measureHistoryPage(store, 19)
            val size = java.io.File(dir, "messages.jsonl").length()
            println("history fileBytes=$size readBytes=$read")
            assertEquals(20, Regex("A{40000}").findAll(page).count())
            assertTrue(read > 0 && read < size * 1.2)

        } finally {
            root.deleteRecursively()
        }
    }

    private fun imageLength(index: Int): Int = when (index) {
        in 0..19 -> 40_000
        in 489..527 -> 2_000_000 + (index - 489) * 44_000
        528 -> 4_400_000
        else -> 0
    }

    private suspend fun measureHistoryPage(store: LocalBackendAdminStore, anchor: Int): String {
        val rows = buildJsonArray {
            repeat(20) { offset ->
                val index = anchor - offset
                val bytes = imageLength(index) * 3 / 4
                val pointer = """{"message_id":"m$index","part_index":1,"bytes":$bytes}"""
                val image = if (bytes > 0) """,{"type":"image","lcp_image":$pointer}""" else ""
                add(Json.parseToJsonElement(
                    """{"id":"m$index","message_type":"user_message","content":[{"type":"text","text":"hi"}$image]}""",
                ))
            }
        }
        val router = AdminRpcRouter()
        val tiers = NativeReadTiers(nativeClient = PagingClient(mapOf(null to rows)), localBackendStore = store)
        ConversationAdminHandlers.register(router, tiers = tiers)
        val params = buildJsonObject { put("conversation_id", "inbox") }
        val context = AdminRpcRequestContext(true, supportsFrameParts = true)
        val started = kotlin.time.TimeSource.Monotonic.markNow()
        val result = router.dispatch(AdminRpcInvocation("test", "message.list", params, context))
        println("history anchor=$anchor hostMs=${started.elapsedNow().inWholeMilliseconds}")
        if (anchor == 528) assertTrue(result.contains("too_large"))
        return result
    }

    @Test
    fun messageGetWalksBeforeCursorUntilMatch() = runTest {
        val client = PagingClient(
            mapOf(
                null to page("n1", "n2", "n3"),
                "n3" to page("o1", "o2", "target"),
            ),
        )
        val router = AdminRpcRouter()
        ConversationAdminHandlers.register(
            router,
            tiers = NativeReadTiers(nativeClient = client),
        )
        val response = Json.parseToJsonElement(
            router.dispatch(
                requestId = "pg",
                method = "message.get",
                params = buildJsonObject {
                    put("conversation_id", "conv-1")
                    put("message_id", "target")
                },
            ),
        ).jsonObject

        assertTrue(response.getValue("success").jsonPrimitive.boolean)
        assertEquals("target", response.getValue("result").jsonObject.getValue("id").jsonPrimitive.content)
        assertEquals(listOf(null, "n3"), client.beforeCursors)
    }

    @Test
    fun smallerPagesPreserveTenThousandMessageSearchWindow() {
        assertEquals(100, ConversationAdminHandlers.MESSAGE_GET_PAGE_LIMIT)
        assertEquals(10_000, ConversationAdminHandlers.MESSAGE_GET_MAX_SEARCHABLE_MESSAGES)
        assertEquals(
            100,
            ConversationAdminHandlers.MESSAGE_GET_MAX_SEARCHABLE_MESSAGES /
                ConversationAdminHandlers.MESSAGE_GET_PAGE_LIMIT,
        )
    }

    private fun pageWithLargeToolReturn(id: String, bodyBytes: Int): JsonArray = buildJsonArray {
        add(
            buildJsonObject {
                put("id", id)
                put("message_type", "tool_return_message")
                put("tool_return", "x".repeat(bodyBytes))
            },
        )
    }

    @Test
    fun messageGetTruncatesLargeToolReturnLikeMessageListDoes() = runTest {
        val bigBody = MessageListWireProjection.TOOL_RETURN_PROJECTION_THRESHOLD_BYTES + 1_000
        val client = PagingClient(mapOf(null to pageWithLargeToolReturn("target", bigBody)))
        val router = AdminRpcRouter()
        ConversationAdminHandlers.register(router, tiers = NativeReadTiers(nativeClient = client))

        val getResponse = Json.parseToJsonElement(
            router.dispatch(
                requestId = "get",
                method = "message.get",
                params = buildJsonObject {
                    put("conversation_id", "conv-1")
                    put("message_id", "target")
                },
            ),
        ).jsonObject.getValue("result").jsonObject

        assertTrue(
            getResponse.getValue("tool_return_truncated").jsonPrimitive.boolean,
            "message.get should truncate an oversized tool_return the same way message.list projection does",
        )
        val truncatedBody = getResponse.getValue("tool_return").jsonPrimitive.content
        assertTrue(truncatedBody.length < bigBody, "truncated body must be smaller than the original")
    }

    @Test
    fun toolReturnGetKeepsFullUntruncatedBody() = runTest {
        val bigBody = MessageListWireProjection.TOOL_RETURN_PROJECTION_THRESHOLD_BYTES + 1_000
        val client = PagingClient(mapOf(null to pageWithLargeToolReturn("target", bigBody)))
        val router = AdminRpcRouter()
        ConversationAdminHandlers.register(router, tiers = NativeReadTiers(nativeClient = client))

        val pointerResponse = Json.parseToJsonElement(
            router.dispatch(
                requestId = "pointer",
                method = "tool_return.get",
                params = buildJsonObject {
                    put("conversation_id", "conv-1")
                    put("message_id", "target")
                },
            ),
        ).jsonObject.getValue("result").jsonObject

        // tool_return.get is the explicit "load the full output" pointer target
        // that message.list's truncation stamp names; it must keep returning
        // the untruncated body regardless of size.
        assertEquals(bigBody, pointerResponse.getValue("tool_return").jsonPrimitive.content.length)
    }
}
