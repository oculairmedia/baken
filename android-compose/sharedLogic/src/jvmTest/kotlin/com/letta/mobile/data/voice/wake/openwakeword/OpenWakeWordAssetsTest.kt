package com.letta.mobile.data.voice.wake.openwakeword

import com.letta.mobile.data.voice.wake.assets.WakeAssetFailure
import com.letta.mobile.data.voice.wake.assets.WakeAssetId
import com.letta.mobile.data.voice.wake.assets.WakeWordAssetState
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import okio.ByteString.Companion.toByteString
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OpenWakeWordAssetsTest {
    @Test
    fun catalogFixtureMatchesPrototype() {
        val path = Path.of("src/commonTest/resources/openwakeword/catalog.json")
        val catalog = checkNotNull(OpenWakeWordCatalog.parse(Files.readString(path)))
        assertEquals(9, catalog.entries.size)
        assertEquals(0.2f, catalog.entries.single { it.modelId == "hey_alba" }.defaultSensitivity)
        assertEquals(listOf("alexa_v1"), catalog.entries.filterNot { it.devOnly }.map { it.modelId })
        assertEquals(9, catalog.entries.map { it.file }.toSet().size)
    }

    @Test
    fun happyPathDownloadsVerifiesCachesAndRemoves() = runTest {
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
            assertIs<WakeWordAssetState.Ready>(assets.ensure(listOf(model.asset)))
            assertEquals(1, requests)
            assertIs<OpenWakeWordCatalogResult.Ready>(assets.refreshCatalog())
            assertIs<WakeWordAssetState.Missing>(assets.state.value)
            assertFalse(Files.exists(directory.resolve("model.onnx.tmp")))
            assets.remove()
            assertFalse(Files.exists(directory.resolve("model.onnx")))
            assertNull(assets.catalog.value)
            assets.close()
        }
    }

    @Test
    fun badDigestIsDiscarded() = runTest {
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
    fun disabledAndUnlistedNeverDownload() = runTest {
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
