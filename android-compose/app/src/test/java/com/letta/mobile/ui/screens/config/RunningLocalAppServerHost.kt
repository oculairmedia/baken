package com.letta.mobile.ui.screens.config

import com.letta.mobile.data.runtime.host.LocalAppServerHost
import com.letta.mobile.data.runtime.host.LocalAppServerLaunch
import com.letta.mobile.data.runtime.host.LocalAppServerLauncher
import com.letta.mobile.data.runtime.host.LocalAppServerProcess
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf

/**
 * The Android host as the app builds it: a single-launch server (node runs once per app process) over an in-process
 * node that is already listening. Like libnode, [kill] only detaches: the process reads as ended.
 */
@Suppress("NoDetachedCoroutineLifecycle") // Unconfined, and nothing outlives the test.
internal fun singleLaunchLocalAppServerHost(): LocalAppServerHost = LocalAppServerHost(
    launcher = object : LocalAppServerLauncher {
        override val singleLaunch = true

        override fun start(launch: LocalAppServerLaunch, tokenFile: String, token: String): LocalAppServerProcess =
            DetachingNode()
    },
    launch = { LocalAppServerLaunch(command = listOf("node"), backendDir = "/tmp/by4vm-110-7-1") },
    readyz = { true },
    scope = CoroutineScope(Dispatchers.Unconfined),
)

private class DetachingNode : LocalAppServerProcess {
    private val exit = CompletableDeferred<Int?>()

    override val stdout: Flow<String> = flowOf("Listening on ws://127.0.0.1:45000")
    override val stderr: Flow<String> = emptyFlow()
    override val isAlive: Boolean get() = !exit.isCompleted

    override suspend fun awaitExit(): Int? = exit.await()

    override fun kill() {
        exit.complete(null)
    }
}
