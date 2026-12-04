package com.letta.mobile.data.voice.wake.openwakeword

import com.letta.mobile.data.voice.wake.assets.WakeAssetFailure
import com.letta.mobile.data.voice.wake.assets.WakeAssetId
import com.letta.mobile.data.voice.wake.assets.WakeWordAssetState
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class OpenWakeWordAssetsTest {
    @Test
    fun happyPathDownloadsVerifiesCachesAndRemoves() = runTest {
        withDirectory { directory ->
            val fixture = checkNotNull(javaClass.getResourceAsStream("/openwakeword/hey_alba.onnx")).use { it.readBytes() }
            val asset = OpenWakeWordCatalog.default.asset
            var requests = 0
            val engine = MockEngine { request ->
                assertEquals("/wakeword/hey_alba.onnx", request.url.encodedPath)
                requests++
                respond(fixture, HttpStatusCode.OK)
            }
            val assets = OpenWakeWordAssets("https://voice.example", engine, FileSystem.SYSTEM, directory.toOkioPath()) { true }
            val ready = assertIs<WakeWordAssetState.Ready>(assets.ensure(listOf(asset)))
            assertContentEquals(fixture, ready.assets.handle(asset.id)!!.bytes())
            assertIs<WakeWordAssetState.Ready>(assets.ensure(listOf(asset)))
            assertEquals(1, requests)
            assertTrue(Files.exists(directory.resolve(asset.id.value)))
            assertFalse(Files.exists(directory.resolve(asset.id.value + ".tmp")))
            assets.remove()
            assertFalse(Files.exists(directory.resolve(asset.id.value)))
            assertIs<WakeWordAssetState.Missing>(assets.state.value)
            assets.close()
        }
    }

    @Test
    fun badDigestIsDiscarded() = runTest {
        withDirectory { directory ->
            val asset = OpenWakeWordCatalog.default.asset
            val engine = MockEngine { respond(ByteArray(asset.byteSize.toInt()), HttpStatusCode.OK) }
            val assets = OpenWakeWordAssets("http://127.0.0.1:18990", engine, FileSystem.SYSTEM, directory.toOkioPath()) { true }
            assertEquals(WakeWordAssetState.Failed(WakeAssetFailure.DIGEST_MISMATCH), assets.ensure(listOf(asset)))
            assertFalse(Files.exists(directory.resolve(asset.id.value)))
            assertFalse(Files.exists(directory.resolve(asset.id.value + ".tmp")))
            assets.close()
        }
    }

    @Test
    fun disabledAndUnlistedNeverDownload() = runTest {
        withDirectory { directory ->
            var enabled = false
            val engine = MockEngine { error("Must not request unapproved models") }
            val assets = OpenWakeWordAssets("https://voice.example", engine, FileSystem.SYSTEM, directory.toOkioPath()) { enabled }
            val model = OpenWakeWordCatalog.default.asset
            assertEquals(WakeWordAssetState.Failed(WakeAssetFailure.NOT_ENABLED), assets.ensure(listOf(model)))
            enabled = true
            val escaped = model.copy(id = WakeAssetId("../escape"))
            assertEquals(WakeWordAssetState.Failed(WakeAssetFailure.NOT_WHITELISTED), assets.ensure(listOf(escaped)))
            assertEquals(WakeWordAssetState.Failed(WakeAssetFailure.NOT_WHITELISTED), assets.ensure(listOf(model.copy(byteSize = 1))))
            assets.close()
        }
    }

    @Test
    fun originAcceptsOptionalTrailingSlashButRejectsPathsQueriesAndFragments() = runTest {
        withDirectory { directory ->
            val engine = MockEngine { error("No request expected") }
            for (origin in listOf("https://voice.example", "https://voice.example/")) {
                val assets = OpenWakeWordAssets(origin, engine, FileSystem.SYSTEM, directory.toOkioPath()) { false }
                assertEquals(WakeWordAssetState.Failed(WakeAssetFailure.NOT_ENABLED), assets.ensure(emptyList()))
                assets.close()
            }
            for (origin in listOf("https://voice.example/path", "https://voice.example/?q=1", "https://voice.example/#a")) {
                assertFailsWith<IllegalArgumentException> {
                    OpenWakeWordAssets(origin, engine, FileSystem.SYSTEM, directory.toOkioPath()) { false }
                }
            }
        }
    }

    private suspend fun withDirectory(block: suspend (Path) -> Unit) {
        val directory = Files.createTempDirectory("openwakeword-test")
        try {
            block(directory)
        } finally {
            Files.list(directory).use { it.forEach(Files::deleteIfExists) }
            Files.deleteIfExists(directory)
        }
    }
}
