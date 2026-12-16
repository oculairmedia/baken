package com.letta.mobile.data.voice.wake.openwakeword

import com.letta.mobile.data.voice.wake.assets.WakeAssetFailure
import com.letta.mobile.data.voice.wake.assets.WakeAssetId
import com.letta.mobile.data.voice.wake.assets.WakeWordAssetState
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.ByteString.Companion.toByteString
import okio.FileSystem
import okio.Path.Companion.toOkioPath

class OpenWakeWordAssetsTest {
    @Test
    fun catalogFixtureMatchesPrototype() {
        val document = checkNotNull(javaClass.getResource("/openwakeword/catalog.json")).readText()
        val catalog = checkNotNull(OpenWakeWordCatalog.parse(document))
        assertEquals(9, catalog.entries.size)
        assertEquals(0.2f, catalog.entries.single { it.modelId.value == "hey_alba" }.defaultSensitivity)
        assertEquals(listOf("alexa_v1"), catalog.entries.filterNot { it.devOnly }.map { it.modelId.value })
        assertEquals(9, catalog.entries.map { it.file }.toSet().size)
    }

    @Test
    fun happyPathDownloadsVerifiesCachesAndRemoves() = runBlocking {
        withDirectory { directory ->
            val bytes = "fake model bytes".encodeToByteArray()
            var requests = 0
            val engine = MockEngine { request ->
                when (request.url.encodedPath) {
                    "/wakeword/catalog.json" -> respond(catalog(bytes), HttpStatusCode.OK)
                    "/wakeword/model.onnx" -> { requests++; respond(bytes, HttpStatusCode.OK) }
                    else -> error("Unexpected URL")
                }
            }
            val assets = OpenWakeWordAssets("https://voice.example", engine, FileSystem.SYSTEM, directory.toOkioPath()) { true }
            val model = assertIs<OpenWakeWordCatalogResult.Ready>(assets.refreshCatalog()).catalog.entries.single()
            val ready = assertIs<WakeWordAssetState.Ready>(assets.ensure(listOf(model.asset)))
            assertContentEquals(bytes, ready.assets.handle(model.asset.id)!!.bytes())
            val cachedReady = assertIs<WakeWordAssetState.Ready>(assets.ensure(listOf(model.asset)))
            assertEquals(1, requests)
            assertIs<OpenWakeWordCatalogResult.Ready>(assets.refreshCatalog())
            assertEquals(cachedReady, assets.state.value)
            assertFalse(Files.exists(directory.resolve("model.onnx.tmp")))
            assets.remove()
            assertFalse(Files.exists(directory.resolve("model.onnx")))
            assertNull(assets.catalog.value)
            assets.close()
        }
    }

    @Test
    fun badDigestIsDiscarded() = runBlocking {
        withDirectory { directory ->
            val original = "model bytes".encodeToByteArray()
            val engine = MockEngine { request ->
                if (request.url.encodedPath.endsWith("catalog.json")) respond(catalog(original))
                else respond(ByteArray(original.size))
            }
            val assets = OpenWakeWordAssets("http://127.0.0.1:18990", engine, FileSystem.SYSTEM, directory.toOkioPath()) { true }
            val model = assertIs<OpenWakeWordCatalogResult.Ready>(assets.refreshCatalog()).catalog.entries.single()
            assertEquals(WakeWordAssetState.Failed(WakeAssetFailure.DIGEST_MISMATCH), assets.ensure(listOf(model.asset)))
            assertFalse(Files.exists(directory.resolve(model.file)))
            assertFalse(Files.exists(directory.resolve(model.file + ".tmp")))
            assets.close()
        }
    }

    @Test
    fun disabledAndUnlistedNeverDownload() = runBlocking {
        withDirectory { directory ->
            var enabled = false
            val bytes = "model".encodeToByteArray()
            val engine = MockEngine { request ->
                check(request.url.encodedPath.endsWith("catalog.json"))
                respond(catalog(bytes))
            }
            val assets = OpenWakeWordAssets("https://voice.example/", engine, FileSystem.SYSTEM, directory.toOkioPath()) { enabled }
            assertEquals(OpenWakeWordCatalogResult.Failed(WakeAssetFailure.NOT_ENABLED), assets.refreshCatalog())
            enabled = true
            val model = assertIs<OpenWakeWordCatalogResult.Ready>(assets.refreshCatalog()).catalog.entries.single()
            val escaped = model.asset.copy(id = WakeAssetId("../escape"))
            assertEquals(WakeWordAssetState.Failed(WakeAssetFailure.NOT_WHITELISTED), assets.ensure(listOf(escaped)))
            assertTrue(assets.catalog.value != null)
            assets.close()
        }
    }

    @Test
    fun catalogRejectsAmbiguousOrUnsafeEntries() {
        val valid = catalog("model".encodeToByteArray())
        assertNull(OpenWakeWordCatalog.parse(valid.replace("model.onnx", "../model.onnx")))
        assertNull(OpenWakeWordCatalog.parse(valid.replace("\"sizeBytes\":5", "\"sizeBytes\":999999999")))
        assertNull(OpenWakeWordCatalog.parse(valid.replace("\"sha256\":\"", "\"sha256\":\"X")))
        val second = valid.substringAfter("[{").substringBefore("}]")
            .replace("\"modelId\":\"model\"", "\"modelId\":\"other\"")
            .replace("model.onnx", "MODEL.onnx")
        assertNull(OpenWakeWordCatalog.parse(valid.replace("}]}", "},{${second}}]}")))
    }

    @Test
    fun catalogRejectsCaseInsensitiveSharedModelAliases() {
        val valid = catalog("model".encodeToByteArray())
        assertNull(OpenWakeWordCatalog.parse(valid.replace("model.onnx", "Melspectrogram.onnx")))
        assertNull(OpenWakeWordCatalog.parse(valid.replace("model.onnx", "Embedding_Model.onnx")))
    }

    @Test
    fun catalogWithUnknownFieldsStillParses() {
        val valid = catalog("model".encodeToByteArray())
        val entryExtra = valid.replace("\"devOnly\":false", "\"devOnly\":false,\"futureField\":{\"a\":1}")
        assertEquals("model", checkNotNull(OpenWakeWordCatalog.parse(entryExtra)).entries.single().modelId.value)
        val topExtra = valid.replaceFirst("{", "{\"schemaVersion\":2,")
        assertEquals(1, checkNotNull(OpenWakeWordCatalog.parse(topExtra)).entries.size)
    }

    @Test
    fun invalidUtf8CatalogFailsWithoutThrowing() = runBlocking {
        withDirectory { directory ->
            val document = catalog("model".encodeToByteArray()).encodeToByteArray() + byteArrayOf(0xC0.toByte(), 0xAF.toByte())
            val engine = MockEngine { respond(document) }
            val assets = OpenWakeWordAssets("https://voice.example", engine, FileSystem.SYSTEM, directory.toOkioPath()) { true }
            assertEquals(OpenWakeWordCatalogResult.Failed(WakeAssetFailure.DIGEST_MISMATCH), assets.refreshCatalog())
            assertNull(assets.catalog.value)
            assets.close()
        }
    }

    @Test
    fun devOnlyModelsAreNotOfferedUnlessAllowed() = runBlocking {
        withDirectory { directory ->
            val bytes = "model bytes".encodeToByteArray()
            val devOnly = catalog(bytes).replace("\"devOnly\":false", "\"devOnly\":true")
            val engine = MockEngine { respond(devOnly) }
            val release = OpenWakeWordAssets("https://voice.example", engine, FileSystem.SYSTEM, directory.toOkioPath()) { true }
            val offered = assertIs<OpenWakeWordCatalogResult.Ready>(release.refreshCatalog()).catalog
            assertEquals(emptyList(), offered.entries)
            release.close()
            val debug = OpenWakeWordAssets(
                "https://voice.example", MockEngine { respond(devOnly) }, FileSystem.SYSTEM, directory.toOkioPath(),
                allowDevOnly = true,
            ) { true }
            val all = assertIs<OpenWakeWordCatalogResult.Ready>(debug.refreshCatalog()).catalog
            assertEquals(listOf("model"), all.entries.map { it.modelId.value })
            debug.close()
        }
    }

    @Test
    fun cancelledEnsureDoesNotLeaveStateDownloading() = runBlocking {
        withDirectory { directory ->
            val bytes = "model bytes".encodeToByteArray()
            val engine = MockEngine { request ->
                if (request.url.encodedPath.endsWith("model.onnx")) { delay(30_000); respond(bytes) } else respond(catalog(bytes))
            }
            val assets = OpenWakeWordAssets("https://voice.example", engine, FileSystem.SYSTEM, directory.toOkioPath()) { true }
            val entry = assertIs<OpenWakeWordCatalogResult.Ready>(assets.refreshCatalog()).catalog.entries.single()
            val job = launch { assets.ensure(listOf(entry.asset)) }
            withTimeout(5_000) { assets.state.first { it is WakeWordAssetState.Downloading } }
            job.cancelAndJoin()
            assertEquals(WakeWordAssetState.Missing, assets.state.value)
            assets.close()
        }
    }

    @Test
    fun failedRefreshKeepsThePreviousCatalog() = runBlocking {
        withDirectory { directory ->
            val bytes = "model bytes".encodeToByteArray()
            var mode = "ok"
            val engine = MockEngine { request ->
                when {
                    request.url.encodedPath.endsWith("model.onnx") -> respond(bytes)
                    mode == "ok" -> respond(catalog(bytes))
                    mode == "garbage" -> respond("{not json")
                    else -> respond("down", HttpStatusCode.InternalServerError)
                }
            }
            val assets = OpenWakeWordAssets("https://voice.example", engine, FileSystem.SYSTEM, directory.toOkioPath()) { true }
            val first = assertIs<OpenWakeWordCatalogResult.Ready>(assets.refreshCatalog()).catalog
            val ready = assertIs<WakeWordAssetState.Ready>(assets.ensure(listOf(first.entries.single().asset)))
            mode = "down"
            assertEquals(OpenWakeWordCatalogResult.Failed(WakeAssetFailure.DOWNLOAD_FAILED), assets.refreshCatalog())
            assertEquals(first, assets.catalog.value)
            assertEquals(ready, assets.state.value)
            mode = "garbage"
            assertEquals(OpenWakeWordCatalogResult.Failed(WakeAssetFailure.DIGEST_MISMATCH), assets.refreshCatalog())
            assertEquals(first, assets.catalog.value)
            assertEquals(ready, assets.state.value)
            assertIs<WakeWordAssetState.Ready>(assets.ensure(listOf(first.entries.single().asset)))
            assets.close()
        }
    }

    @Test
    fun offlineColdStartKeepsCachedModelsWhitelisted() = runBlocking {
        withDirectory { directory ->
            val bytes = "model bytes".encodeToByteArray()
            val online = MockEngine { request ->
                if (request.url.encodedPath.endsWith("catalog.json")) respond(catalog(bytes)) else respond(bytes)
            }
            val first = OpenWakeWordAssets("https://voice.example", online, FileSystem.SYSTEM, directory.toOkioPath()) { true }
            val model = assertIs<OpenWakeWordCatalogResult.Ready>(first.refreshCatalog()).catalog.entries.single()
            assertIs<WakeWordAssetState.Ready>(first.ensure(listOf(model.asset)))
            first.close()

            val offline = MockEngine { error("offline") }
            val second = OpenWakeWordAssets("https://voice.example", offline, FileSystem.SYSTEM, directory.toOkioPath()) { true }
            assertEquals(model, second.catalog.value?.entries?.single())
            assertIs<WakeWordAssetState.Ready>(second.ensure(listOf(model.asset)))
            second.close()

            val disabled = OpenWakeWordAssets("https://voice.example", offline, FileSystem.SYSTEM, directory.toOkioPath()) { false }
            assertEquals(WakeWordAssetState.Failed(WakeAssetFailure.NOT_ENABLED), disabled.ensure(listOf(model.asset)))
            disabled.close()
        }
    }

    @Test
    fun corruptPersistedCatalogIsIgnored() = runBlocking {
        withDirectory { directory ->
            Files.writeString(directory.resolve("catalog.json"), "{not json")
            val engine = MockEngine { error("offline") }
            val assets = OpenWakeWordAssets("https://voice.example", engine, FileSystem.SYSTEM, directory.toOkioPath()) { true }
            assertNull(assets.catalog.value)
            assets.close()
        }
    }

    @Test
    fun sizeMismatchedModelDownloadIsRejected() = runBlocking {
        withDirectory { directory ->
            val bytes = "model bytes".encodeToByteArray()
            for (served in listOf(bytes + 1, bytes.copyOf(bytes.size - 1))) {
                val engine = MockEngine { request ->
                    if (request.url.encodedPath.endsWith("catalog.json")) respond(catalog(bytes)) else respond(served)
                }
                val assets = OpenWakeWordAssets("https://voice.example", engine, FileSystem.SYSTEM, directory.toOkioPath()) { true }
                val model = assertIs<OpenWakeWordCatalogResult.Ready>(assets.refreshCatalog()).catalog.entries.single()
                assertEquals(WakeWordAssetState.Failed(WakeAssetFailure.DIGEST_MISMATCH), assets.ensure(listOf(model.asset)))
                assertFalse(Files.exists(directory.resolve(model.file)))
                assets.close()
            }
        }
    }

    @Test
    fun non200ResponsesFailTheDownload() = runBlocking {
        withDirectory { directory ->
            val bytes = "model bytes".encodeToByteArray()
            val engine = MockEngine { request ->
                if (request.url.encodedPath.endsWith("catalog.json")) respond(catalog(bytes)) else respond(bytes, HttpStatusCode.NotFound)
            }
            val assets = OpenWakeWordAssets("https://voice.example", engine, FileSystem.SYSTEM, directory.toOkioPath()) { true }
            val model = assertIs<OpenWakeWordCatalogResult.Ready>(assets.refreshCatalog()).catalog.entries.single()
            assertEquals(WakeWordAssetState.Failed(WakeAssetFailure.DOWNLOAD_FAILED), assets.ensure(listOf(model.asset)))
            assets.close()
            val redirecting = MockEngine { respond("", HttpStatusCode.Found) }
            val other = OpenWakeWordAssets("https://voice.example", redirecting, FileSystem.SYSTEM, directory.toOkioPath()) { true }
            assertEquals(OpenWakeWordCatalogResult.Failed(WakeAssetFailure.DOWNLOAD_FAILED), other.refreshCatalog())
            other.close()
        }
    }

    @Test
    fun oversizedCatalogIsRejected() = runBlocking {
        withDirectory { directory ->
            val padding = " ".repeat(256 * 1024 - catalog("m".encodeToByteArray()).length + 1)
            val oversized = (catalog("m".encodeToByteArray()) + padding).encodeToByteArray()
            assertEquals(256 * 1024 + 1, oversized.size)
            val engine = MockEngine { respond(oversized) }
            val assets = OpenWakeWordAssets("https://voice.example", engine, FileSystem.SYSTEM, directory.toOkioPath()) { true }
            assertEquals(OpenWakeWordCatalogResult.Failed(WakeAssetFailure.DIGEST_MISMATCH), assets.refreshCatalog())
            assertNull(assets.catalog.value)
            assets.close()
        }
    }

    @Test
    fun stalledHostTimesOutInsteadOfHoldingTheLock() = runBlocking {
        withDirectory { directory ->
            val engine = MockEngine { delay(30_000); respond("") }
            val assets = OpenWakeWordAssets(
                "https://voice.example", engine, FileSystem.SYSTEM, directory.toOkioPath(), requestTimeoutMillis = 200,
            ) { true }
            assertEquals(OpenWakeWordCatalogResult.Failed(WakeAssetFailure.DOWNLOAD_FAILED), assets.refreshCatalog())
            // The lock was released: the next call is served rather than queued behind the stalled one.
            assertEquals(OpenWakeWordCatalogResult.Failed(WakeAssetFailure.DOWNLOAD_FAILED), assets.refreshCatalog())
            assets.close()
        }
    }

    @Test
    fun originMustBeABareHttpHost() {
        val engine = MockEngine { respond("") }
        val bad = listOf(
            "https://voice.example/path", "https://voice.example?x=1", "https://voice.example#frag",
            "https://user:pw@voice.example", "ftp://voice.example", "https://voice example", "https://",
        )
        for (origin in bad) {
            assertFailsWith<IllegalArgumentException>(origin) {
                OpenWakeWordAssets(origin, engine, FileSystem.SYSTEM, Path.of("unused").toOkioPath()) { true }
            }
        }
        OpenWakeWordAssets("https://voice.example/", engine, FileSystem.SYSTEM, Path.of("unused").toOkioPath()) { true }.close()
    }

    private fun catalog(bytes: ByteArray): String = """{"entries":[{"modelId":"model","label":"Hello model",
        |"file":"model.onnx","sha256":"${bytes.toByteString().sha256().hex()}","sizeBytes":${bytes.size},
        |"defaultSensitivity":0.5,"licence":"test","devOnly":false}]}""".trimMargin()

    private suspend fun withDirectory(block: suspend (Path) -> Unit) {
        val directory = Files.createTempDirectory("openwakeword-test")
        try {
            block(directory)
        } finally {
            if (Files.exists(directory)) {
                Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
            }
        }
    }
}
