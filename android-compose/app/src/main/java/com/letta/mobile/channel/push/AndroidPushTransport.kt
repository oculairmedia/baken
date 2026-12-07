package com.letta.mobile.channel.push

import android.os.Build
import com.letta.mobile.data.model.IrohServerAddress
import com.letta.mobile.data.model.LettaConfig
import com.letta.mobile.data.push.IrohAdminRpcPushClient
import com.letta.mobile.data.push.PushDistributorInfo
import com.letta.mobile.data.push.PushHostConnection
import com.letta.mobile.data.push.PushRegistrationAuthorizer
import com.letta.mobile.data.push.PushRegistrationCoordinator
import com.letta.mobile.data.push.PushRegistrationStore
import com.letta.mobile.data.push.PushTransportStatus
import com.letta.mobile.data.push.PushTransport
import com.letta.mobile.data.push.PushTransportStartup
import com.letta.mobile.data.push.PushCallbackQueue
import com.letta.mobile.data.push.wire.WebPushSubscriptionRequest
import com.letta.mobile.data.repository.api.ISettingsRepository
import com.letta.mobile.data.repository.modelcontrol.AdminRpcInvoker
import com.letta.mobile.data.session.SessionGraph
import com.letta.mobile.data.session.SessionManager
import com.letta.mobile.data.storage.SecureSettingsStore
import com.letta.mobile.data.transport.ChannelTransportState
import com.letta.mobile.util.Telemetry
import dagger.Lazy
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonElement
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

/** Android binds a distributor and the current authenticated session to the shared registration lifecycle. */
@Singleton
class AndroidPushTransport @Inject constructor(
    private val settings: Lazy<ISettingsRepository>,
    private val sessions: Lazy<SessionManager>,
    private val registrar: AndroidPushRegistrar,
    secureSettings: Lazy<SecureSettingsStore>,
) : PushTransport, PushTransportStartup, PushRegistrationAuthorizer {
    internal val callbacks = PushCallbackQueue()
    private val coordinator by lazy {
        PushRegistrationCoordinator(PushRegistrationStore(secureSettings.get()), registrar) { UUID.randomUUID().toString() }
    }
    override val status: StateFlow<PushTransportStatus> get() = coordinator.status

    private val invalidating = ConcurrentHashMap<String, Int>()
    private val started = AtomicBoolean()
    @Volatile private var allowIngress = true
    private val refresh = MutableStateFlow(0)

    /** Called once by application startup with the process scope. */
    @OptIn(ExperimentalCoroutinesApi::class)
    override fun start(scope: CoroutineScope) {
        if (!started.compareAndSet(false, true)) return
        callbacks.start(scope)
        scope.launch(Dispatchers.IO) {
            val settings = settings.get()
            val connection = sessions.get().currentGraph.flatMapLatest { it.channelTransport.state }
            combine(settings.activeConfig, settings.configs, connection, refresh) { _, _, _, _ -> Unit }.collect {
                runSafely {
                    val savedHosts = settings.configs.value.mapNotNull { it.pushHost() }.toSet()
                    coordinator.synchronize(activeHost(), savedHosts, currentConnection())
                }
            }
        }
    }

    /** Requests a retry using the already-authenticated host connection, when one is ready. */
    override fun syncNow() { refresh.update { it + 1 } }

    /** Reads the distributor list for the Android setting. */
    override fun selectedDistributorId(): String? = coordinator.selectedDistributorId(activeHost())

    override fun availableDistributors(): List<PushDistributorInfo> = registrar.availableDistributors()

    /** Changes distributor preference and schedules a registration refresh. */
    override suspend fun selectDistributor(id: String) {
        coordinator.select(id)
        syncNow()
    }

    /** Persists the ingress gate before releasing any distributor registrations. */
    override suspend fun setEnabled(enabled: Boolean) {
        if (!enabled) allowIngress = false
        coordinator.setEnabled(enabled, currentConnection())
        if (enabled) allowIngress = true
        syncNow()
    }

    override fun accepts(instance: String): Boolean {
        if (!allowIngress || invalidating.containsKey(instance)) return false
        val host = activeHost() ?: return false
        return settings.get().configs.value.any { it.pushHost() == host } && coordinator.accepts(host, instance)
    }

    internal fun endpoint(instance: String, url: String, publicKey: String?, auth: String?) = invalidate(instance) {
        val endpoint = if (!publicKey.isNullOrBlank() && !auth.isNullOrBlank() && url.isNotBlank()) {
            WebPushSubscriptionRequest(url, publicKey, auth, Build.MODEL)
        } else null
        coordinator.endpoint(instance, endpoint, activeHost())
        if (endpoint != null) syncNow()
    }

    internal fun lost(instance: String) = invalidate(instance) {
        coordinator.lost(instance, activeHost(), currentConnection())
    }

    internal fun temporarilyUnavailable(instance: String) = invalidate(instance) {
        coordinator.temporarilyUnavailable(instance, activeHost())
    }

    private fun invalidate(instance: String, action: suspend () -> Unit) {
        synchronized(invalidating) {
            invalidating.merge(instance, 1, Int::plus)
            callbacks.enqueue {
                action()
                synchronized(invalidating) {
                    invalidating.computeIfPresent(instance) { _, pending -> (pending - 1).takeIf { it > 0 } }
                }
            }
        }
    }

    private fun activeHost(): String? = settings.get().activeConfig.value?.pushHost()

    private fun currentConnection(): PushHostConnection? {
        val host = activeHost() ?: return null
        val manager = sessions.get()
        val graph = manager.current
        if (!graph.isConnectedTo(host)) return null
        val transport = graph.channelTransport
        val pinned = AdminRpcInvoker.overTransport { transport }
        val guarded = AdminRpcInvoker { method, params ->
            check(activeHost() == host && manager.current === graph && graph.isConnectedTo(host))
            val result = withTimeoutOrNull(RPC_DEADLINE) { RpcResult(pinned.invoke(method, params)) }
            check(result != null && activeHost() == host && manager.current === graph && graph.isConnectedTo(host))
            result.value
        }
        return PushHostConnection(host, transport.hostCapabilities, IrohAdminRpcPushClient(guarded))
    }

    private suspend fun runSafely(action: suspend () -> Unit) {
        try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Telemetry.event("WebPush", "registrationFailed")
        }
    }

    private class RpcResult(val value: JsonElement?)

    private companion object {
        val RPC_DEADLINE = 5.seconds
    }

    private fun LettaConfig.pushHost(): String? {
        if (mode != LettaConfig.Mode.SELF_HOSTED) return null
        return runCatching { IrohServerAddress.parse(serverUrl).endpointIdHex }.getOrNull()
    }

    private fun SessionGraph.isConnectedTo(host: String): Boolean =
        capturedConfig?.pushHost() == host && channelTransport.hostNodeId == host &&
            channelTransport.state.value is ChannelTransportState.Connected
}
