package ca.oculair.baken.data.update

import ca.oculair.baken.data.model.DisplayNames
import dev.nucleusframework.nativehttp.NativeHttpClient
import dev.nucleusframework.updater.InstallFailure
import dev.nucleusframework.updater.NucleusUpdater
import dev.nucleusframework.updater.UpdateEvent
import dev.nucleusframework.updater.UpdateInfo
import dev.nucleusframework.updater.UpdateResult
import dev.nucleusframework.updater.provider.GitHubProvider
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Keeps Nucleus release metadata, download paths, and serialized actions behind [DesktopUpdater]. */
internal class NucleusDesktopUpdater(
    private val scope: CoroutineScope,
    runtime: () -> NucleusUpdater,
    private val install: (NucleusUpdater, File) -> Unit = { updater, file -> updater.installAndRestart(file) },
) : DesktopUpdater {
    private val updater by lazy(runtime)
    private val action = Mutex()
    private val stateFlow = MutableStateFlow(DesktopUpdateState())
    override val state = stateFlow.asStateFlow()
    private var offer: UpdateInfo? = null
    private var verifiedInstaller: File? = null

    override fun checkForUpdates() = launchAction("Update check failed.") {
        offer = null
        verifiedInstaller = null
        stateFlow.value = DesktopUpdateState(DesktopUpdatePhase.Checking)
        if (!updater.isUpdateSupported()) {
            stateFlow.value = DesktopUpdateState(
                DesktopUpdatePhase.Unsupported,
                message = "Updates are managed externally for this build type.",
            )
            return@launchAction
        }

        stateFlow.value = when (val result = updater.checkForUpdates()) {
            is UpdateResult.Available -> {
                offer = result.info
                val version = result.info.version
                DesktopUpdateState(DesktopUpdatePhase.Available, version, message = "Version $version is available.")
            }
            UpdateResult.NotAvailable -> DesktopUpdateState(DesktopUpdatePhase.UpToDate, message = "${DisplayNames.PRODUCT} is up to date.")
            is UpdateResult.Error -> throw result.exception
        }
    }

    override fun downloadUpdate() = launchAction("Download failed.") {
        if (stateFlow.value.phase != DesktopUpdatePhase.Available) return@launchAction
        val info = offer ?: return@launchAction
        verifiedInstaller = null
        stateFlow.value = DesktopUpdateState(DesktopUpdatePhase.Downloading, info.version)
        var candidate: File? = null
        updater.downloadUpdate(info).collect { progress ->
            progress.file?.let { candidate = it }
            stateFlow.update { it.copy(progressPercent = progress.percent.toInt().coerceIn(0, 100)) }
        }

        verifiedInstaller = checkNotNull(candidate) { "No verified installer was returned." }
        stateFlow.value = DesktopUpdateState(
            DesktopUpdatePhase.ReadyToInstall,
            info.version,
            progressPercent = 100,
            message = "Download verified with SHA-512 and ready to install.",
        )
    }

    override fun installUpdateAndRestart() = launchAction("Installation failed.") {
        if (stateFlow.value.phase != DesktopUpdatePhase.ReadyToInstall) return@launchAction
        val installer = verifiedInstaller ?: return@launchAction
        verifiedInstaller = null
        offer = null
        stateFlow.value = DesktopUpdateState()
        install(updater, installer)
    }

    override fun consumeUpdateMessage(): String? =
        installNotice(updater.consumeUpdateEvent(), updater.consumeInstallFailure())

    // Report native installer, feed, and file failures to Settings while preserving cancellation.
    @Suppress("TooGenericExceptionCaught")
    private fun launchAction(failureMessage: String, block: suspend CoroutineScope.() -> Unit) {
        scope.launch(Dispatchers.IO) {
            action.withLock {
                try {
                    block()
                    ensureActive()
                } catch (cancelled: CancellationException) {
                    verifiedInstaller = null
                    offer = null
                    stateFlow.value = DesktopUpdateState()
                    throw cancelled
                } catch (failed: Exception) {
                    verifiedInstaller = null
                    offer = null
                    stateFlow.value = DesktopUpdateState(DesktopUpdatePhase.Failed, message = failed.message ?: failureMessage)
                }
            }
        }
    }
}

/** Nucleus consumes both markers once and filters stale versions. Never surface raw installer output. */
internal fun installNotice(event: UpdateEvent?, failure: InstallFailure?): String? = when {
    event != null -> "Updated from ${event.previousVersion} to ${event.newVersion}"
    failure != null -> "Update failed (exit code ${failure.exitCode}). See nucleus-install.log in the app data folder."
    else -> null
}

internal fun publicReleaseUpdater(): NucleusUpdater = NucleusUpdater {
    provider = GitHubProvider(owner = DesktopReleaseFeed.OWNER, repo = DesktopReleaseFeed.REPOSITORY)
    httpClient = NativeHttpClient.create()
    channel = DesktopReleaseFeed.channelFor(currentVersion)
}
