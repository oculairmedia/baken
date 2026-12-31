package ca.oculair.baken.data.timeline

import ca.oculair.baken.data.controller.node.iroh.AdminRpcInvocation
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRequestContext
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRouter
import ca.oculair.baken.data.controller.node.iroh.ConversationAdminHandlers
import ca.oculair.baken.data.controller.node.iroh.NativeReadTiers
import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.testutil.FakeChannelTransport
import ca.oculair.baken.testutil.FakeSettingsRepository
import ca.oculair.baken.data.timeline.snapshot.TimelineScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * letta-mobile-71orq: older-message pagination (scroll up for history) over
 * message.list admin_rpc so it works in iroh:// mode instead of hard-failing at
 * the LettaApiClient purity choke-point.
 */
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34], manifest = org.robolectric.annotation.Config.NONE)
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class IrohAdminRpcTimelineTransportOlderMessagesTest {
    private fun transport(fake: FakeChannelTransport): IrohAdminRpcTimelineTransport {
        val settings = FakeSettingsRepository(
            initialActiveConfig = LettaConfig(
                id = "iroh",
                mode = LettaConfig.Mode.SELF_HOSTED,
                serverUrl = "iroh://EndpointTicket",
            ),
        )
        return IrohAdminRpcTimelineTransport(fake, settings)
    }

    private fun ok(result: String) = AppServerInboundFrame.AdminRpcResponse(
        requestId = "req",
        success = true,
        result = Json.parseToJsonElement(result),
    )

    @Test
    fun `shouldUseIroh true for iroh backend`() {
        assertTrue(transport(FakeChannelTransport()).shouldUseIroh())
    }

    @Test
    fun `listOlderConversationMessages cursors on before and decodes`() = runTest {
        val fake = FakeChannelTransport().apply {
            adminRpcHandler = { _, _, _ ->
                ok("""[{"id":"letta-msg-10","message_type":"assistant_message","content":"older"}]""")
            }
        }

        val messages = transport(fake).listOlderConversationMessages(
            conversationId = "conv-1",
            beforeMessageId = "letta-msg-20",
            limit = 20,
        )

        val call = fake.adminRpcCalls.single()
        assertEquals("message.list", call.method)
        assertTrue("path carries before cursor", call.path.contains("before=letta-msg-20"))
        assertTrue("path carries limit", call.path.contains("limit=20"))
        assertTrue("path scopes to the conversation", call.path.contains("/v1/conversations/conv-1/messages"))
        assertEquals(1, messages.size)
        assertEquals("letta-msg-10", messages.single().id)
    }

    @Test
    fun `listOlderConversationMessages tolerates explicit-null optional fields`() = runTest {
        val fake = FakeChannelTransport().apply {
            adminRpcHandler = { _, _, _ ->
                ok("""[{"id":"letta-msg-10","message_type":"assistant_message","content":"older","tool_return":null}]""")
            }
        }

        val messages = transport(fake).listOlderConversationMessages("conv-1", "letta-msg-20", 20)

        assertEquals(1, messages.size)
    }

    /**
     * letta-mobile-w9k3f: MessageListPageGuard wraps a page as
     * { messages, has_more, next_before } whenever it trims an oversized window — i.e. on
     * exactly the long conversations users care about. Both message.list paths in this
     * transport decoded that wrapper straight into a ListSerializer and threw
     * "Expected JsonArray, but had JsonObject", so hydration failed and the conversation
     * rendered empty.
     */
    @Test
    fun `listConversationMessages decodes the trimmed wrapper shape`() = runTest {
        val fake = FakeChannelTransport().apply {
            adminRpcHandler = { _, _, _ ->
                ok(
                    """{"messages":[{"id":"letta-msg-30","message_type":"assistant_message","content":"newest"}],""" +
                        """"has_more":true,"next_before":"letta-msg-30"}""",
                )
            }
        }

        val messages = transport(fake).listConversationMessages(ConversationId("conv-1"), limit = 50)

        assertEquals(1, messages.size)
        assertEquals("letta-msg-30", messages.single().id)
    }

    @Test
    fun `typed page preserves trimmed next-before and ownership`() = runTest {
        val fake = FakeChannelTransport().apply {
            adminRpcHandler = { _, _, _ ->
                ok(
                    """{"messages":[{"id":"letta-msg-31","message_type":"assistant_message","content":"older"}],""" +
                        """"has_more":true,"next_before":"letta-msg-31"}""",
                )
            }
        }
        val request = TimelineRemotePageRequest(
            scope = TimelineScope("backend", "conv-1"),
            requestId = TimelineRequestId("request-1"),
            selectionGeneration = TimelineSelectionGeneration(4),
            order = TimelineRemoteOrder.NewestFirst,
            continuation = TimelineContinuation.Before(TimelineMessageId("letta-msg-40")),
            budget = TimelinePageBudget(20, 1024),
        )

        val page = transport(fake).listConversationMessagePage(request) as TimelineRemotePageResult.Page

        assertEquals(request.requestId, page.requestId)
        assertEquals(request.selectionGeneration, page.selectionGeneration)
        assertEquals(TimelineContinuation.Before(TimelineMessageId("letta-msg-31")), page.nextContinuation)
        assertEquals(true, page.hasMore)
        assertTrue(fake.adminRpcCalls.single().path.contains("before=letta-msg-40"))
    }

    @Test
    fun `typed page URL encodes reserved continuation characters`() = runTest {
        val fake = FakeChannelTransport().apply { adminRpcHandler = { _, _, _ -> ok("[]") } }
        val request = typedRequest(TimelineContinuation.Before(TimelineMessageId("id/a?b&c=d")))

        transport(fake).listConversationMessagePage(request)

        assertTrue(fake.adminRpcCalls.single().path.contains("before=id%2Fa%3Fb%26c%3Dd"))
    }

    @Test
    fun `trimmed oldest-first initial derives after continuation`() = runTest {
        val fake = FakeChannelTransport().apply {
            adminRpcHandler = { _, _, _ ->
                ok("""{"messages":[{"id":"first","message_type":"assistant_message","content":"a"},
{"id":"last","message_type":"assistant_message","content":"b"}],
"has_more":true,"next_before":"wrong-direction"}""")
            }
        }
        val request = typedRequest(TimelineContinuation.Initial, TimelineRemoteOrder.OldestFirst)

        val page = transport(fake).listConversationMessagePage(request) as TimelineRemotePageResult.Page

        assertEquals(TimelineContinuation.After(TimelineMessageId("last")), page.nextContinuation)
    }

    @Test
    fun `trimmed after request derives after continuation and reaches no-progress classifier`() = runTest {
        val previous = TimelineContinuation.After(TimelineMessageId("last"))
        val fake = FakeChannelTransport().apply {
            adminRpcHandler = { _, _, _ ->
                ok("""{"messages":[{"id":"last","message_type":"assistant_message","content":"duplicate"}],
"has_more":true,"next_before":"wrong-direction"}""")
            }
        }
        val request = typedRequest(previous, TimelineRemoteOrder.OldestFirst)

        val result = transport(fake).listConversationMessagePage(request, TimelinePageProgress(previous, 1, 0))

        assertTrue(result is TimelineRemotePageResult.NoProgress)
    }

    @Test
    fun `blank next-before is malformed for before request`() = runTest {
        val fake = FakeChannelTransport().apply {
            adminRpcHandler = { _, _, _ ->
                ok("""{"messages":[{"id":"old","message_type":"assistant_message","content":"a"}],
"has_more":true,"next_before":" "}""")
            }
        }

        assertThrows(TimelineRemotePageException.MalformedPage::class.java) {
            kotlinx.coroutines.runBlocking {
                transport(fake).listConversationMessagePage(typedRequest(TimelineContinuation.Before(TimelineMessageId("cursor"))))
            }
        }
    }

    @Test
    fun oversizedPageRetriesAtSameCursor() = runTest {
        val paths = mutableListOf<String>()
        val fake = FakeChannelTransport().apply {
            adminRpcHandler = { _, path, _ ->
                paths += path
                val text = if (paths.size == 1) "x".repeat(5000) else "ok"
                ok("""[{"id":"a","message_type":"assistant_message","content":"$text"}]""")
            }
        }
        transport(fake).listConversationMessagePage(typedRequest(TimelineContinuation.Before(TimelineMessageId("cursor"))))
        assertEquals(2, paths.size)
        assertTrue(paths.all { "before=cursor" in it })
        assertTrue("limit=10" in paths.last())
    }

    @Test
    fun failedOlderPageUsesPlainLanguage() {
        val fake = FakeChannelTransport().apply {
            adminRpcHandler = { _, _, _ -> ok("[]").copy(success = false) }
        }
        val request = typedRequest(TimelineContinuation.Before(TimelineMessageId("cursor")))
        val failure = assertThrows(TimelineRemotePageException.Transport::class.java) {
            kotlinx.coroutines.runBlocking { transport(fake).listConversationMessagePage(request) }
        }
        assertEquals("Older messages are taking too long to load.", failure.message)
    }

    @Test
    fun allHistoryFitsReleasedClientIncludingTriplePictureUnit() = runTest {
        val rows = historyFixture()
        val client = mockk<AppServerClient>()
        coEvery { client.conversationMessagesList(any()) } coAnswers {
            val command = firstArg<AppServerCommand.ConversationMessagesList>()
            val end = command.query?.get("before")?.jsonPrimitive?.content?.toInt() ?: rows.size
            val limit = command.query?.get("limit")?.jsonPrimitive?.content?.toInt() ?: 64
            AppServerInboundFrame.ConversationMessagesListResponse(
                command.requestId, true, JsonArray(rows.subList(maxOf(0, end - limit), end).reversed()),
            )
        }
        val router = AdminRpcRouter()
        ConversationAdminHandlers.register(router, NativeReadTiers(nativeClient = client))
        val fake = FakeChannelTransport().apply {
            adminRpcHandler = { method, path, _ ->
                val params = buildJsonObject {
                    put("conversation_id", "conv-1")
                    path.substringAfter('?').split('&').forEach { put(it.substringBefore('='), it.substringAfter('=')) }
                }
                val context = AdminRpcRequestContext(true, supportsFrameParts = true)
                val reply = router.dispatch(AdminRpcInvocation("req", method, params, context))
                ok(Json.parseToJsonElement(reply).jsonObject.getValue("result").toString())
            }
        }
        val reader = transport(fake)
        val received = mutableListOf<String>()
        var cursor: TimelineContinuation = TimelineContinuation.Initial
        var largest = 0L
        while (received.size < rows.size) {
            val request = typedRequest(cursor).copy(budget = TimelinePageBudget(64, 2L * 1024 * 1024))
            val page = reader.listConversationMessagePage(request) as TimelineRemotePageResult.Page
            assertTrue(page.decodedBodyBytes < 2L * 1024 * 1024)
            page.records.forEach { record ->
                val id = record.identity.value.toInt()
                if (rows[id]["tool_return"] != null) {
                    val message = record.message as ca.oculair.baken.data.model.ToolReturnMessage
                    val parts = message.toolReturnRaw as JsonArray
                    assertEquals(if (id == 649) 3 else 1, parts.size)
                    parts.forEach { verifyPicture(it.jsonObject, id == 49) }
                }
            }
            largest = maxOf(largest, page.decodedBodyBytes)
            received += page.records.map { it.identity.value }
            cursor = page.nextContinuation ?: break
        }
        println("history client largest=$largest")
        assertEquals((0 until 650).toList(), received.map { it.toInt() }.sorted())
    }

    private fun verifyPicture(part: kotlinx.serialization.json.JsonObject, damaged: Boolean) {
        if (damaged) {
            assertEquals("too_large", part.getValue("unavailable_reason").jsonPrimitive.content)
            return
        }
        val source = part.getValue("source").jsonObject
        assertEquals("image/jpeg", source.getValue("media_type").jsonPrimitive.content)
        val bytes = java.util.Base64.getDecoder().decode(source.getValue("data").jsonPrimitive.content)
        assertEquals(0xff, bytes[0].toInt() and 255)
        assertEquals(0xd8, bytes[1].toInt() and 255)
        val decoded = javax.imageio.ImageIO.read(bytes.inputStream())
        assertEquals(1600, decoded.width)
        assertEquals(800, decoded.height)
    }

    private fun screen(
        seed: Int, transparent: Boolean = false, format: String = "png", damaged: Boolean = false,
    ): kotlinx.serialization.json.JsonObject {
        val image = java.awt.image.BufferedImage(1800, 900, if (transparent) 2 else 1)
        val random = java.util.Random(seed.toLong())
        for (y in 0 until 900) {
            for (x in 0 until 1800) {
                val noise = random.nextInt(1 shl 24) and 0x070707
                val shade = x * 220 / 1800
                val rgb = if (seed == 5 || format == "gif") shade * 0x010101 + noise else random.nextInt()
                if (y >= 510 || seed == 5 && y >= 400 || format == "gif") image.setRGB(x, y, rgb or -0x1000000)
            }
        }
        val graphics = image.createGraphics()
        graphics.color = java.awt.Color.WHITE
        repeat(12) { graphics.drawString("Conversation $seed: message $it", 40, 40 + it * 32) }
        graphics.dispose()
        val output = java.io.ByteArrayOutputStream()
        check(javax.imageio.ImageIO.write(image, format, output))
        val bytes = output.toByteArray()
        if (damaged) bytes.fill(0)
        val data = java.util.Base64.getEncoder().encodeToString(bytes)
        if (format == "png") check(data.length in 2_000_000..3_700_000) { "screen $seed: ${data.length}" }
        return buildJsonObject {
            put("type", "image")
            put("source", buildJsonObject {
                put("type", "base64")
                put("media_type", "image/$format")
                put("data", data)
            })
        }
    }

    private fun historyFixture(): List<kotlinx.serialization.json.JsonObject> {
        val pictures = mapOf(
            649 to List(3) { screen(it) },
            549 to listOf(screen(3)),
            449 to listOf(screen(4)),
            349 to listOf(screen(5)),
            249 to listOf(screen(6, transparent = true)),
            149 to listOf(screen(7, format = "gif")),
            49 to listOf(screen(8, damaged = true)),
        )
        return List(650) { index ->
            buildJsonObject {
                put("id", index.toString().padStart(4, '0'))
                if (index in pictures) {
                    put("message_type", "tool_return_message")
                    put("tool_return", JsonArray(pictures.getValue(index)))
                } else {
                    put("message_type", "assistant_message")
                    put("content", "row $index")
                }
            }
        }
    }

    private fun typedRequest(
        continuation: TimelineContinuation,
        order: TimelineRemoteOrder = TimelineRemoteOrder.NewestFirst,
    ) = TimelineRemotePageRequest(
        scope = TimelineScope("backend", "conv-1"),
        requestId = TimelineRequestId("request-extra"),
        selectionGeneration = TimelineSelectionGeneration(5),
        order = order,
        continuation = continuation,
        budget = TimelinePageBudget(20, 4096),
    )

    @Test
    fun `listOlderConversationMessages decodes the trimmed wrapper shape`() = runTest {
        val fake = FakeChannelTransport().apply {
            adminRpcHandler = { _, _, _ ->
                ok(
                    """{"messages":[{"id":"letta-msg-31","message_type":"assistant_message","content":"older"}],""" +
                        """"has_more":true,"next_before":"letta-msg-31"}""",
                )
            }
        }

        val messages = transport(fake).listOlderConversationMessages("conv-1", "letta-msg-40", 20)

        assertEquals(1, messages.size)
        assertEquals("letta-msg-31", messages.single().id)
    }
}
