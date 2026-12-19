package ca.oculair.baken.channel.push

import ca.oculair.baken.data.node.carrier.NodePeerIdentity
import ca.oculair.baken.data.push.PushInstance
import ca.oculair.baken.data.push.IrohAdminRpcPushClient
import ca.oculair.baken.data.push.PushDistributorInfo
import ca.oculair.baken.data.push.PushHostConnection
import ca.oculair.baken.data.push.PushRegistrationAuthorizer
import ca.oculair.baken.data.push.PushRegistrationCoordinator
import ca.oculair.baken.data.push.PushRegistrationStore
import ca.oculair.baken.data.push.PushTransportStatus
import ca.oculair.baken.data.push.PushTransport
import ca.oculair.baken.data.push.PushTransportStartup
import ca.oculair.baken.data.push.PushCallbackQueue
import ca.oculair.baken.data.push.activePushHost
import ca.oculair.baken.data.push.pushHost
import ca.oculair.baken.data.repository.api.ISettingsRepository
import ca.oculair.baken.data.repository.modelcontrol.AdminRpcInvoker
import ca.oculair.baken.data.session.SessionGraph
import ca.oculair.baken.data.session.SessionManager
import ca.oculair.baken.data.transport.ChannelTransportState
import ca.oculair.baken.util.Telemetry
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
import org.unifiedpush.android.connector.data.PushEndpoint

/** Android binds a distributor and the current authenticated session to the shared registration lifecycle. */
@Singleton
class AndroidPushTransport @Inject constructor(
    private val settings: Lazy<ISettingsRepository>,
    private val sessions: Lazy<SessionManager>,
    private val registrar: AndroidPushRegistrar,
    registrationStore: Lazy<PushRegistrationStore>,
) : PushTransport, PushTransportStartup, PushRegistrationAuthorizer {
    internal val callbacks = PushCallbackQueue()
    private val coordinator by lazy {
        PushRegistrationCoordinator(registrationStore.get(), registrar) { PushInstance(UUID.randomUUID().toString()) }
    }
    override val status: StateFlow<PushTransportStatus> get() = coordinator.status

    private val invalidating = ConcurrentHashMap<PushInstance, InvalidationToken>()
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
                    val savedHosts = settings.configs.value.mapNotNull { it.pushHost()?.let(::NodePeerIdentity) }.toSet()
                    coordinator.synchronize(activeHost, savedHosts, currentConnection())
                }
            }
        }
    }

    /** Requests a retry using the already-authenticated host connection, when one is ready. */
    override fun syncNow() { refresh.update { it + 1 } }

    /** Reads the distributor list for the Android setting. */
    override fun selectedDistributorId(): String? = coordinator.selectedDistributorId(activeHost)

    override fun availableDistributors(): List<PushDistributorInfo> = registrar.availableDistributors()

    /** Changes distributor preference and schedules a registration refresh. */
    override suspend fun selectDistributor(id: String) {
        val distributor = availableDistributors().firstOrNull { it.id == id }
        if (distributor != null) coordinator.select(distributor)
        syncNow()
    }

    /** Persists the ingress gate before releasing any distributor registrations. */
    override suspend fun setEnabled(enabled: Boolean) {
        if (!enabled) allowIngress = false
        coordinator.setEnabled(enabled, currentConnection())
        if (enabled) allowIngress = true
        syncNow()
    }

    override fun authorizedHost(instance: String): String? {
        if (!allowIngress || invalidating.containsKey(PushInstance(instance))) return null
        return settings.get().activePushHost()?.takeIf { coordinator.accepts(NodePeerIdentity(it), PushInstance(instance)) }
    }

    internal fun endpoint(instance: PushInstance, endpoint: PushEndpoint) = invalidate(instance) {
        val request = registrar.subscription(endpoint)
        coordinator.endpoint(instance, request, activeHost)
        if (request != null) syncNow()
    }

    internal fun lost(instance: PushInstance) = invalidate(instance) {
        coordinator.lost(instance, activeHost, currentConnection())
    }

    internal fun temporarilyUnavailable(instance: PushInstance) = invalidate(instance) {
        coordinator.temporarilyUnavailable(instance, activeHost)
    }

    private fun invalidate(instance: PushInstance, action: suspend () -> Unit) {
        synchronized(invalidating) {
            // Only successful processing of the latest callback can reopen ingress for this instance.
            val token = InvalidationToken()
            invalidating[instance] = token
            callbacks.enqueue {
                action()
                invalidating.remove(instance, token)
            }
        }
    }

    private val activeHost: NodePeerIdentity? get() = settings.get().activeConfig.value?.pushHost()?.let(::NodePeerIdentity)

    private fun currentConnection(): PushHostConnection? {
        val host = activeHost ?: return null
        val manager = sessions.get()
        val graph = manager.current
        if (!graph.isConnectedTo(host)) return null
        val transport = graph.channelTransport
        val pinned = AdminRpcInvoker.overTransport { transport }
        val guarded = AdminRpcInvoker { method, params ->
            check(activeHost == host && manager.current === graph && graph.isConnectedTo(host))
            val result = withTimeoutOrNull(RPC_DEADLINE) { RpcResult(pinned.invoke(method, params)) }
            check(result != null && activeHost == host && manager.current === graph && graph.isConnectedTo(host))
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

    private class InvalidationToken

    private class RpcResult(val value: JsonElement?)

    private companion object {
        val RPC_DEADLINE = 5.seconds
    }

    private fun SessionGraph.isConnectedTo(host: NodePeerIdentity): Boolean =
        capturedConfig?.pushHost() == host.value && channelTransport.hostNodeId == host.value &&
            channelTransport.state.value is ChannelTransportState.Connected
}
