package ca.oculair.baken.runtime.local

import android.util.Log
import ca.oculair.baken.data.model.LettaConfig
import java.io.File
import kotlinx.coroutines.flow.StateFlow
import ca.oculair.baken.data.controller.node.iroh.pins.AgentPinsRoutes
import ca.oculair.baken.data.controller.node.iroh.shellstate.ShellStateRoutes
import ca.oculair.baken.data.repository.api.ISettingsRepository
import ca.oculair.baken.data.runtime.OnDeviceModelFollowPolicy
import ca.oculair.baken.data.runtime.OnDeviceModelFollower
import ca.oculair.baken.data.runtime.OnDeviceServedModel
import ca.oculair.baken.data.runtime.host.LocalAppServerHost
import ca.oculair.baken.data.session.LocalRuntimeDialer
import ca.oculair.baken.data.session.ProcessScope
import ca.oculair.baken.data.transport.appserver.AppServerReadinessExpectation
import ca.oculair.baken.data.transport.appserver.AppServerWebSocketDial
import ca.oculair.baken.data.transport.iroh.DirectAppServerDial
import ca.oculair.baken.data.transport.iroh.IrohConnectConfig
import ca.oculair.baken.data.transport.iroh.directDialRouter
import ca.oculair.baken.data.transport.iroh.openDirectAppServerDial
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * letta-mobile-by4vm.110.6: how the session's App Server channel reaches the on-device runtime. Each
 * dial takes a lease on the one [LocalAppServerHost] (the first starts node: asset extraction on a
 * new install, then ~3 s to listen), points the runtime's model provider at the configured model,
 * and dials `ws://127.0.0.1:<port>` with the lease's capability token. Closing the dial releases
 * the lease; the in-process node keeps running for the app process (decision D3).
 */
@Singleton
class AndroidLocalRuntimeDialer @Inject constructor(
    private val host: LocalAppServerHost,
    private val launchSource: AndroidLocalAppServerLaunchSource,
    private val settingsRepository: ISettingsRepository,
    @param:ProcessScope private val scope: CoroutineScope,
) : LocalRuntimeDialer {
    override suspend fun dial(config: IrohConnectConfig): DirectAppServerDial = dialWithCurrentModel(
        settingsRepository.activeConfig,
        connect = { open(launchSource.prepareModel(it)) },
    ) { dial, current ->
        runCatching { launchSource.prepareModel(current, dial.client) }
            .onFailure { dial.close("Model setup failed") }
            .getOrThrow()
        current?.let(EmbeddedLettaCodeModelSelection::from)?.let { followDeviceModel(dial, it) }
    }

    private suspend fun open(backendDir: File): DirectAppServerDial {
        val lease = host.acquire()
        return openDirectAppServerDial(
            target = AppServerWebSocketDial(
                serverUrl = lease.serverUrl,
                bearerToken = lease.bearerToken,
                readiness = AppServerReadinessExpectation.LocalBackend,
                requestTimeoutMs = LOCAL_REQUEST_TIMEOUT_MS,
            ),
            scope = scope,
            router = directDialRouter(backendDir.absolutePath, backendDir.toPath().let { storage ->
                listOf(AgentPinsRoutes.forOnDeviceHost(storage, scope), ShellStateRoutes.forOnDeviceHost(storage, scope))
            }),
            release = lease::close,
        )
    }

    /**
     * letta-mobile-by4vm.121.18: each dial is when the runtime starts serving a device model (first
     * start, and a Settings model change), so existing on-device agents and conversation overrides
     * move to it here (shared [OnDeviceModelFollower] policy). Best effort, off the dial's path.
     */
    private fun followDeviceModel(dial: DirectAppServerDial, selection: EmbeddedLettaCodeModelSelection) {
        val served = OnDeviceServedModel(selection.lettaCodeModelHandle, selection.maxTokens)
        if (!selection.requiresOnDeviceModel || !OnDeviceModelFollowPolicy.isOnDeviceHandle(served.handle)) return
        scope.launch {
            runCatching { OnDeviceModelFollower(dial.client) { "follow-$it-${UUID.randomUUID()}" }.follow(served) }
                .onSuccess { plan ->
                    Log.i(TAG, "device model follow: served=$served agents=${plan.agents.size} conversations=${plan.conversations.size}")
                }
                .onFailure { error -> Log.w(TAG, "device model follow failed: served=$served", error) }
        }
    }

    private companion object {
        const val TAG = "LocalAppServer"

        /** agent_create runs memfs git on the phone: ~30–40 s on a Pixel 9 Pro. */
        const val LOCAL_REQUEST_TIMEOUT_MS = 90_000L
    }
}

/** Startup can outlive a Settings change. Only the current selection may configure the live channel. */
internal suspend fun <T> dialWithCurrentModel(
    active: StateFlow<LettaConfig?>,
    connect: suspend (LettaConfig?) -> T,
    configure: suspend (T, LettaConfig?) -> Unit,
): T {
    val connection = connect(active.value)
    configure(connection, active.value)
    return connection
}
