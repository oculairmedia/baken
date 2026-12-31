package ca.oculair.baken.data.controller.node.iroh.preview

import ca.oculair.baken.data.controller.node.iroh.restoreHistoryImages
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import ca.oculair.baken.data.controller.node.iroh.LocalBackendAdminStore
import ca.oculair.baken.data.model.ConversationId
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.Base64
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class ImagePreviewsTest {
    @Test
    fun boundedHistoryOriginals() {
        val bytes = png(1, 350).copyOf(3_500_000)
        val ids = (1..64).map(Int::toString)
        val rows = JsonArray(ids.map { id ->
            Json.parseToJsonElement(
                """{"id":"$id","content":[{"type":"image","lcp_image":{"message_id":"$id","part_index":0,"bytes":${bytes.size}}}]}""",
            )
        })
        fun request(): Int = kotlinx.coroutines.runBlocking {
            val refs = mutableListOf<java.lang.ref.WeakReference<String>>()
            var peak = 0
            val previews = restoreHistoryImages(rows, rows, { keys, project, full ->
                keys.asSequence().takeWhile { !full() }.associateWith { id ->
                    val data = Base64.getEncoder().encodeToString(bytes)
                    refs.add(java.lang.ref.WeakReference(data))
                    System.gc()
                    peak = maxOf(peak, refs.count { it.get() != null })
                    project(buildJsonObject {
                        put("id", id)
                        put("content", JsonArray(listOf(buildJsonObject {
                            put("type", "image")
                            put("data", data)
                        })))
                    })
                }
            }) { error("unexpected fetch") } as JsonArray
            assertEquals(ids, previews.map { it.jsonObject.getValue("id").jsonPrimitive.content })
            assertTrue("original_image" in previews.first().toString())
            peak
        }
        val peaks = listOf(1, 3).map { n ->
            val pools = java.lang.management.ManagementFactory.getMemoryPoolMXBeans().filter {
                it.type == java.lang.management.MemoryType.HEAP
            }
            System.gc()
            pools.forEach { it.resetPeakUsage() }
            val jobs = List(n) { java.util.concurrent.CompletableFuture.supplyAsync { request() } }
            val peak = jobs.maxOf { it.join() }
            println("requests=$n originals=$peak heap=${pools.sumOf { it.peakUsage.used }}")
            peak
        }
        assertTrue(peaks.all { it <= 4 }, peaks.toString())
    }

    @Test
    fun rendersTwoDistinctPicturesConcurrentlyButNeverThree() {
        val dir = Files.createTempDirectory("renders").toFile()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        val entered = java.util.concurrent.CountDownLatch(2)
        val release = java.util.concurrent.CountDownLatch(1)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        try {
            val cache = PreviewCache(dir) { _, _ ->
                calls.incrementAndGet()
                entered.countDown()
                release.await()
                Preview(1, 1, byteArrayOf(1))
            }
            val jobs = listOf(1, 1, 2, 3).map { id -> pool.submit { cache.get(byteArrayOf(id.toByte()), 800) } }
            assertTrue(entered.await(3, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(2, calls.get())
            release.countDown()
            jobs.forEach { it.get(3, java.util.concurrent.TimeUnit.SECONDS) }
            assertEquals(3, calls.get())
        } finally {
            release.countDown()
            pool.shutdownNow()
            dir.deleteRecursively()
        }
    }

    @Test
    fun packingMeasuresJpegsInsteadOfPointerBytes() = runTest {
        val bytes = png(1, 350)
        val data = Base64.getEncoder().encodeToString(bytes)
        val ids = listOf("a", "b")
        val rows = JsonArray(ids.map { id ->
            Json.parseToJsonElement(
                """{"id":"$id","content":[{"type":"image","lcp_image":{"message_id":"$id","part_index":0,"bytes":${bytes.size}}}]}""",
            )
        })
        val originals = ids.associateWith { id ->
            Json.parseToJsonElement("""{"id":"$id","content":[{"type":"image","data":"$data"}]}""").jsonObject
        }
        val previews = restoreHistoryImages(rows, rows, { _, project, _ ->
            originals.mapValues { project(it.value) }
        }) { error("unexpected fetch") }
        assertTrue(previews.toString().length < 1_500_000)
        assertTrue((previews as JsonArray).all { "original_image" in it.toString() })
    }

    @Test
    fun nativeToolResultUsesTranscriptIdAndOriginalPartOrder() {
        val dir = Files.createTempDirectory("native-tool").toFile()
        try {
            val key = Base64.getUrlEncoder().withoutPadding().encodeToString("conversation:local-conv-1".encodeToByteArray())
            val folder = dir.resolve("conversations/$key").apply { mkdirs() }
            folder.resolve("conversation.json").writeText("""{"id":"local-conv-1","agent_id":"agent-local-1"}""")
            folder.resolve("messages.jsonl").writeText(
                """{"id":"ui-msg-643","role":"toolResult","toolCallId":"call641","content":[
                    {"type":"image","mimeType":"image/png","data":"YWJj"},{"type":"text","text":"caption"}]}
                """.trimIndent().replace("\n", ""),
            )
            val rows = LocalBackendAdminStore(dir).imageRows(ConversationId("local-conv-1"), setOf("ui-msg-643"))
            val original = ImagePreviews.original(rows.getValue("ui-msg-643"), 0)
            assertEquals("YWJj", original.getValue("source").jsonObject.getValue("data").jsonPrimitive.content)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun fallbackSkipsOversizedRowsAndSharesOneDeadline() = runTest {
        val rows = JsonArray(listOf(4_000_000, 200_000, 200_000).mapIndexed { id, bytes ->
            Json.parseToJsonElement(
                """{"id":"$id","content":[{"lcp_image":{"message_id":"$id","part_index":0,"bytes":$bytes}},"keep"]}""",
            )
        })
        val calls = mutableListOf<Int>()
        val result = restoreHistoryImages(rows, rows, { _, _, _ -> emptyMap() }) {
            calls += it
            delay(5.seconds)
            null
        } as JsonArray
        assertEquals(listOf(1), calls)
        assertEquals(2000L, testScheduler.currentTime)
        assertEquals(listOf("0", "1", "2"), result.map { it.jsonObject.getValue("id").jsonPrimitive.content })
        assertTrue(result.all { "too_large" in it.toString() && "keep" in it.toString() })
    }

    private fun png(seed: Int, start: Int = 100): ByteArray {
        val image = BufferedImage(1800, 650, BufferedImage.TYPE_INT_ARGB)
        val random = java.util.Random(seed.toLong())
        for (y in start until 650) {
            for (x in 0 until 1800) image.setRGB(x, y, random.nextInt() or -16777216)
        }
        return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }

    @Test
    fun previewScalesFirstFrameFlattensAlphaAndReusesCache() {
        val directory = Files.createTempDirectory("history-pictures").toFile()
        try {
            val bytes = png(1)
            val cache = PreviewCache(directory)
            val first = checkNotNull(cache.get(bytes, 1600))
            val file = directory.listFiles()!!.single()
            file.setLastModified(1000)
            val hit = checkNotNull(cache.get(bytes, 1600))
            assertTrue(file.lastModified() > 1000 && hit.jpeg.contentEquals(first.jpeg))
            val decoded = ImageIO.read(hit.jpeg.inputStream())
            assertEquals(1600, decoded.width)
            assertEquals(-1, decoded.getRGB(10, 10))
            PreviewCache(directory, 1).get(bytes, 800)
            assertTrue(directory.listFiles()!!.isEmpty())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun aFormatTheHostCannotDrawTravelsAsItIsWhileItFits() {
        fun row(length: Int) = buildJsonObject {
            put("id", "test")
            put("content", JsonArray(listOf(buildJsonObject {
                put("type", "image")
                put("source", buildJsonObject { put("type", "base64"); put("media_type", "image/webp"); put("data", "A".repeat(length)) })
            })))
        }
        val small = row(400_000)
        assertEquals(small, ImagePreviews.row(small))
        val marked = ImagePreviews.original(ImagePreviews.row(row(1_200_000)), 0)
        assertEquals("too_large", marked.getValue("unavailable_reason").jsonPrimitive.content)
        assertTrue(marked.containsKey("original_image"))
    }

    @Test
    fun aSmallPictureSurvivesBesideTwoThatOverfillThePage() {
        fun image(mime: String, data: String) = buildJsonObject {
            put("type", "image")
            put("source", buildJsonObject { put("type", "base64"); put("media_type", mime); put("data", data) })
        }
        // A real WebP header; this host has no WebP reader, so neither of the two gets a preview.
        val header = byteArrayOf(82, 73, 70, 70, 0, 0, 0, 0, 87, 69, 66, 80, 86, 80, 56, 32)
        val webp = image("image/webp", Base64.getEncoder().encodeToString(header + ByteArray(600_000)))
        val dot = ByteArrayOutputStream().also { ImageIO.write(BufferedImage(20, 20, BufferedImage.TYPE_INT_RGB), "png", it) }
        val png = image("image/png", Base64.getEncoder().encodeToString(dot.toByteArray()))
        val row = buildJsonObject { put("id", "test"); put("content", JsonArray(listOf(webp, webp, png))) }

        val page = ImagePreviews.page(JsonArray(listOf(row))) as JsonArray
        assertTrue(page.toString().length <= 1_500_000)
        assertEquals(webp, ImagePreviews.original(page.single(), 0))
        val overflow = ImagePreviews.original(page.single(), 1)
        assertEquals("too_large", overflow.getValue("unavailable_reason").jsonPrimitive.content)
        assertTrue(overflow.containsKey("original_image"), "it can still be opened")
        assertEquals(png, ImagePreviews.original(page.single(), 2), "the small one is not lost with it")
    }

    @Test
    fun previewNeverChangesOriginal() {
        val data = Base64.getEncoder().encodeToString(png(2))
        val part = buildJsonObject {
            put("type", "image")
            put("source", buildJsonObject { put("type", "base64"); put("media_type", "image/png"); put("data", data) })
        }
        val row = buildJsonObject { put("id", "test"); put("content", JsonArray(listOf(part))) }
        val preview = ImagePreviews.original(ImagePreviews.row(row), 0)
        assertEquals("image/jpeg", preview.getValue("source").jsonObject.getValue("media_type").jsonPrimitive.content)
        assertEquals(part, ImagePreviews.original(row, 0))
        assertTrue(preview.containsKey("original_image"))
    }
}
