package ca.oculair.baken.data.update

import dev.nucleusframework.updater.NucleusUpdater
import dev.nucleusframework.updater.InstallFailure
import dev.nucleusframework.updater.UpdateEvent
import dev.nucleusframework.updater.UpdateLevel
import dev.nucleusframework.updater.provider.GenericProvider
import dev.nucleusframework.updater.testing.FeedFault
import dev.nucleusframework.updater.testing.UpdateFeedServer
import java.io.File
import java.time.Instant
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** Runs the release check, verified download, and handoff through a loopback updater feed. */
class NucleusDesktopUpdaterContractTest {
    @Test
    fun startupUsesOnlyTheExitCodeAndPrefersAConfirmedUpdate() {
        val failure = InstallFailure("1.1.0", 12, "private installer output")
        val event = UpdateEvent("1.0.0", "1.1.0", UpdateLevel.MINOR)
        assertEquals("Update failed (exit code 12). See nucleus-install.log in the app data folder.", installNotice(null, failure))
        assertEquals("Updated from 1.0.0 to 1.1.0", installNotice(event, failure))
        assertEquals(null, installNotice(null, null))
    }

    @Test
    fun downloadsThePrereleaseChannelAndHandsOffOnlyTheVerifiedInstaller(): Unit = runBlocking {
        withFeed("1.0.0-beta.1", "2.0.0-beta.2") { feed, installer, updater, installed ->
            updater.checkForUpdates()
            assertEquals("2.0.0-beta.2", updater.awaitPhase(DesktopUpdatePhase.Available, feed).version)
            updater.downloadUpdate()
            assertEquals(100, updater.awaitPhase(DesktopUpdatePhase.ReadyToInstall, feed).progressPercent)
            updater.installUpdateAndRestart()
            assertContentEquals(installer.readBytes(), withTimeout(15.seconds) { installed.await() })
            assertTrue(feed.requests.any { request -> request.path.substringAfterLast('/').startsWith("beta") })
        }
    }

    @Test
    fun aTruncatedDownloadCannotBeInstalledAndCanBeRetried(): Unit = runBlocking {
        withFeed("1.0.0", "2.0.0") { feed, installer, updater, installed ->
            updater.checkForUpdates()
            updater.awaitPhase(DesktopUpdatePhase.Available, feed)
            feed.fault(FeedFault.Truncate(afterBytes = 32), installer.name, times = 1)
            updater.downloadUpdate()
            updater.awaitPhase(DesktopUpdatePhase.Failed, feed)
            updater.installUpdateAndRestart()

            updater.checkForUpdates()
            updater.awaitPhase(DesktopUpdatePhase.Available, feed)
            updater.downloadUpdate()
            updater.awaitPhase(DesktopUpdatePhase.ReadyToInstall, feed)
            updater.installUpdateAndRestart()
            assertContentEquals(installer.readBytes(), withTimeout(15.seconds) { installed.await() })
        }
    }

    @Test
    fun checksumMismatchCannotBecomeReadyToInstall(): Unit = runBlocking {
        withFeed("1.0.0", "2.0.0") { feed, installer, updater, _ ->
            updater.checkForUpdates()
            updater.awaitPhase(DesktopUpdatePhase.Available, feed)
            feed.fault(FeedFault.Corrupt(), installer.name)
            updater.downloadUpdate()
            assertTrue(updater.awaitPhase(DesktopUpdatePhase.Failed, feed).message.orEmpty().contains("SHA-512"))
        }
    }

    @Test
    fun distinguishesUpToDateFromAFailedCheck(): Unit = runBlocking {
        withFeed("2.0.0", "2.0.0") { feed, _, updater, _ ->
            updater.checkForUpdates()
            val upToDate = updater.awaitPhase(DesktopUpdatePhase.UpToDate, feed)
            assertTrue(upToDate.message.orEmpty().contains("is up to date"))

            feed.fault(FeedFault.Status(503), "*.yml")
            updater.checkForUpdates()
            val failed = updater.awaitPhase(DesktopUpdatePhase.Failed, feed)
            assertTrue(failed.message.orEmpty().contains("503"))
            // The feed sends the status before appending to its request log on the server thread.
            val recorded = withTimeoutOrNull(5.seconds) {
                while (feed.requests.none { it.status == 503 && it.path.endsWith(".yml") }) delay(10)
                true
            }
            assertTrue(recorded == true, "Expected a 503 manifest request. Feed requests: ${feed.requests}")
        }
    }

    private suspend fun CoroutineScope.withFeed(
        current: String,
        release: String,
        block: suspend (UpdateFeedServer, File, DesktopUpdater, CompletableDeferred<ByteArray>) -> Unit,
    ) {
        val temporary = createTempDirectory("desktop-updater-contract").toFile()
        try {
            UpdateFeedServer().use { feed ->
                val os = System.getProperty("os.name").lowercase()
                val (platform, format, suffix) = when {
                    // The production Exe target builds NSIS with an unsuffixed .exe name.
                    "win" in os -> Triple("win", "exe", "exe")
                    "mac" in os -> Triple("mac", "zip", "zip")
                    else -> Triple("linux", "appimage", "AppImage")
                }
                val arch = if (System.getProperty("os.arch") in setOf("aarch64", "arm64")) "arm64" else "x64"
                val installer = File(temporary, "baken-$release-$platform-$arch.$suffix")
                    .also { it.writeBytes(ByteArray(4096) { index -> index.toByte() }) }
                feed.publish(release, listOf(installer), channel = DesktopReleaseFeed.channelFor(release), releaseDate = Instant.EPOCH)
                val installed = CompletableDeferred<ByteArray>()
                val updater = NucleusDesktopUpdater(
                    scope = this,
                    runtime = {
                        NucleusUpdater {
                            currentVersion = current
                            channel = DesktopReleaseFeed.channelFor(current)
                            executableType = format
                            provider = GenericProvider(feed.baseUrl)
                            differentialDownload = false
                            cacheDir = File(temporary, "cache")
                        }
                    },
                    install = { _, verified ->
                        installed.complete(verified.readBytes())
                        verified.delete()
                        verified.parentFile.delete()
                    },
                )
                block(feed, installer, updater, installed)
            }
        } finally {
            temporary.deleteRecursively()
        }
    }

    private suspend fun DesktopUpdater.awaitPhase(phase: DesktopUpdatePhase, feed: UpdateFeedServer): DesktopUpdateState =
        withTimeoutOrNull(15.seconds) { state.first { it.phase == phase } }
            ?: error("Expected $phase, observed ${state.value}. Feed requests: ${feed.requests}")
}
