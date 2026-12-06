package com.letta.mobile.data.update

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

/** The observable phases of checking, verifying, and applying a desktop update. */
enum class DesktopUpdatePhase {
    Idle,
    Checking,
    Available,
    Downloading,
    ReadyToInstall,
    UpToDate,
    Unsupported,
    Failed,
}

/** Update information safe to render. The verified installer's path stays in the updater. */
data class DesktopUpdateState(
    val phase: DesktopUpdatePhase = DesktopUpdatePhase.Idle,
    val version: String? = null,
    val progressPercent: Int = 0,
    val message: String? = null,
)

/** Desktop release operations, owned by the host scope that presents them. */
interface DesktopUpdater {
    /** The current update and the result of the most recent operation. */
    val state: StateFlow<DesktopUpdateState>

    /** Check the build's configured channel for an eligible release. */
    fun checkForUpdates()

    /** Download and verify the currently offered update. */
    fun downloadUpdate()

    /** Apply the verified installer and relaunch the desktop app. */
    fun installUpdateAndRestart()

    /** Consume the previous installation's marker once at startup, on an I/O thread. */
    fun consumeUpdateMessage(): String?

    companion object {
        /** Use the public desktop release feed for the lifetime of [scope]. */
        fun create(scope: CoroutineScope): DesktopUpdater = NucleusDesktopUpdater(scope, ::publicReleaseUpdater)
    }
}
