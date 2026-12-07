package com.letta.mobile.data.push

import com.letta.mobile.data.clientstore.SecurePushRegistrationStore
import com.letta.mobile.data.node.carrier.NodePeerIdentity
import com.letta.mobile.data.push.wire.WebPushSubscriptionRequest
import com.letta.mobile.data.push.wire.WebPushWire
import com.letta.mobile.data.repository.modelcontrol.AdminRpcInvoker
import com.letta.mobile.data.repository.modelcontrol.ModelControlException
import com.letta.mobile.data.storage.InMemorySecureSettingsStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PushRegistrationCoordinatorTest {
    @Test
    fun onlyTheCurrentConfirmedInstanceSurvivesRestartAndDisconnection() = runTest {
        val fixture = Fixture()
        val coordinator = fixture.coordinator
        fixture.sync()
        assertEquals(listOf("instance-1"), fixture.registrar.registered)
        coordinator.endpoint(PushInstance("instance-1"), Endpoint, Host)
        assertFalse(coordinator.accepts(Host, PushInstance("instance-1")))
        fixture.sync()
        assertIs<PushTransportStatus.Active>(coordinator.status.value)
        fixture.sync(connection = null)
        assertIs<PushTransportStatus.Active>(coordinator.status.value)
        assertTrue(fixture.restart().accepts(Host, PushInstance("instance-1")))
        assertFalse(fixture.restart().accepts(NodePeerIdentity("other-host"), PushInstance("instance-1")))
        assertEquals(emptyList(), fixture.registrar.unregistered)
    }

    @Test
    fun coldStartRestoresSavedAcknowledgementBeforeAnyHostRpcReturns() = runTest {
        val fixture = Fixture()
        fixture.sync()
        fixture.coordinator.endpoint(PushInstance("instance-1"), Endpoint, Host)
        fixture.sync()

        val restored = fixture.restart()
        assertIs<PushTransportStatus.Resolving>(restored.status.value)
        val releaseConfig = CompletableDeferred<Unit>()
        fixture.beforeConfig = { releaseConfig.await() }
        val refresh = launch(start = CoroutineStart.UNDISPATCHED) {
            restored.synchronize(Host, setOf(Host), fixture.hostConnection)
        }

        try {
            assertIs<PushTransportStatus.Active>(restored.status.value)
            assertFalse(refresh.isCompleted)
        } finally {
            releaseConfig.complete(Unit)
        }
        refresh.join()
    }

    @Test
    fun coldStartWithoutSavedAcknowledgementEnablesFallbackWithoutAConnection() = runTest {
        val fixture = Fixture()
        assertIs<PushTransportStatus.Resolving>(fixture.coordinator.status.value)

        fixture.sync(connection = null)

        assertIs<PushTransportStatus.Unconfigured>(fixture.coordinator.status.value)
    }

    @Test
    fun keyRotationAndHostRemovalFenceLateCallbacks() = runTest {
        val fixture = Fixture()
        fixture.sync()
        fixture.coordinator.endpoint(PushInstance("instance-1"), Endpoint, Host)
        fixture.sync()
        fixture.vapid = "new-key"
        fixture.sync()
        fixture.coordinator.endpoint(PushInstance("instance-1"), Endpoint, Host)
        assertEquals(listOf("instance-1", "instance-2"), fixture.registrar.registered)
        assertFalse(fixture.coordinator.accepts(Host, PushInstance("instance-1")))
        fixture.coordinator.endpoint(PushInstance("instance-2"), Endpoint, Host)
        fixture.sync()
        assertTrue(fixture.coordinator.accepts(Host, PushInstance("instance-2")))
        fixture.coordinator.synchronize(null, emptySet(), fixture.hostConnection)
        assertFalse(fixture.restart().accepts(Host, PushInstance("instance-2")))
        assertEquals(listOf("instance-1", "instance-2"), fixture.registrar.unregistered)
        assertEquals(WebPushWire.SUBSCRIPTION_DELETE, fixture.calls.last())
    }

    @Test
    fun unavailableOrRejectedHostNeverDisplacesFallback() = runTest {
        val fixture = Fixture()
        fixture.sync(fixture.hostConnectionWithoutCapability)
        assertIs<PushTransportStatus.HostUnsupported>(fixture.coordinator.status.value)
        assertTrue(fixture.calls.isEmpty())
        fixture.sync()
        fixture.coordinator.endpoint(PushInstance("instance-1"), Endpoint, Host)
        fixture.rejectSubscription = true
        fixture.sync()
        assertIs<PushTransportStatus.Unavailable>(fixture.coordinator.status.value)
        assertFalse(fixture.coordinator.accepts(Host, PushInstance("instance-1")))
    }

    @Test
    fun definitiveRejectionDemotesAnActiveRegistrationAndPersistsTheIngressFence() = runTest {
        for (refusal in listOf("push.subscription.unsupported_proxy", "invalid_request")) {
            val fixture = Fixture()
            fixture.sync()
            fixture.coordinator.endpoint(PushInstance("instance-1"), Endpoint, Host)
            fixture.sync()
            assertTrue(fixture.coordinator.accepts(Host, PushInstance("instance-1")))

            fixture.subscriptionRefusal = refusal
            fixture.sync()

            assertIs<PushTransportStatus.Unavailable>(fixture.coordinator.status.value)
            assertFalse(fixture.restart().accepts(Host, PushInstance("instance-1")))
            fixture.sync(connection = null)
            assertIs<PushTransportStatus.Unconfigured>(fixture.coordinator.status.value)

            fixture.subscriptionRefusal = null
            fixture.sync()
            assertIs<PushTransportStatus.Active>(fixture.coordinator.status.value)
            assertTrue(fixture.restart().accepts(Host, PushInstance("instance-1")))
        }
    }

    @Test
    fun aTransientSetErrorKeepsAConfirmedRegistrationActive() = runTest {
        val fixture = Fixture()
        fixture.sync()
        fixture.coordinator.endpoint(PushInstance("instance-1"), Endpoint, Host)
        fixture.sync()

        fixture.rejectSubscription = true
        fixture.sync()

        assertIs<PushTransportStatus.Active>(fixture.coordinator.status.value)
        assertTrue(fixture.restart().accepts(Host, PushInstance("instance-1")))
    }

    @Test
    fun aDistributorOutageForAnInactiveHostRevokesItsSavedAcknowledgement() = runTest {
        val fixture = Fixture()
        val instance = PushInstance("instance-1")
        fixture.sync()
        fixture.coordinator.endpoint(instance, Endpoint, Host)
        fixture.sync()
        val otherHost = NodePeerIdentity("other-host")
        fixture.coordinator.synchronize(otherHost, setOf(Host, otherHost), connection = null)

        fixture.coordinator.temporarilyUnavailable(instance, otherHost)

        assertIs<PushTransportStatus.Unconfigured>(fixture.coordinator.status.value)
        assertFalse(fixture.restart().accepts(Host, instance))
        fixture.sync(connection = null)
        assertIs<PushTransportStatus.Unconfigured>(fixture.coordinator.status.value)
    }

    @Test
    fun disablingPersistsTheIngressFence() = runTest {
        val fixture = Fixture()
        fixture.sync()
        fixture.coordinator.endpoint(PushInstance("instance-1"), Endpoint, Host)
        fixture.sync()
        fixture.coordinator.setEnabled(false, fixture.hostConnection)
        assertIs<PushTransportStatus.Unconfigured>(fixture.coordinator.status.value)
        assertFalse(fixture.restart().accepts(Host, PushInstance("instance-1")))
        assertEquals(listOf("instance-1"), fixture.registrar.unregistered)
        assertEquals(WebPushWire.SUBSCRIPTION_DELETE, fixture.calls.last())
    }

    @Test
    fun distributorPreferenceAndExternalDefaultTakePriorityOverEmbedded() {
        val embedded = PushDistributorInfo("self", "Embedded", true)
        val external = PushDistributorInfo("other", "External", false)
        assertEquals(external, selectPushDistributor(listOf(embedded, external), null, "other"))
        assertEquals(embedded, selectPushDistributor(listOf(embedded, external), "self", "other"))
        assertEquals(embedded, selectPushDistributor(listOf(embedded), null, null))
        assertEquals(null, selectPushDistributor(emptyList(), null, null))
    }

    private class Fixture {
        var vapid = "current-key"
        var rejectSubscription = false
        var subscriptionRefusal: String? = null
        var beforeConfig: suspend () -> Unit = {}
        val calls = mutableListOf<String>()
        val registrar = RecordingRegistrar()
        private val settings = InMemorySecureSettingsStore()
        private var instances = 0
        val coordinator = restart()
        private val client = IrohAdminRpcPushClient(AdminRpcInvoker { method, _ ->
            calls += method
            when (method) {
                WebPushWire.CONFIG_GET -> {
                    beforeConfig()
                    JsonObject(mapOf("vapidPublicKey" to JsonPrimitive(vapid), "supported" to JsonPrimitive(true)))
                }
                WebPushWire.SUBSCRIPTION_SET -> {
                    check(!rejectSubscription)
                    subscriptionRefusal?.let { throw ModelControlException(it) }
                    JsonObject(emptyMap())
                }
                else -> JsonObject(emptyMap())
            }
        })
        val hostConnection = PushHostConnection(Host, setOf(WebPushWire.CAPABILITY), client)
        val hostConnectionWithoutCapability = PushHostConnection(Host, emptySet(), client)

        suspend fun sync(connection: PushHostConnection? = hostConnection) =
            coordinator.synchronize(Host, setOf(Host), connection)

        fun restart() = PushRegistrationCoordinator(SecurePushRegistrationStore(settings), registrar) {
            PushInstance("instance-${++instances}")
        }
    }

    private class RecordingRegistrar : PushTransportRegistrar {
        val registered = mutableListOf<String>()
        val unregistered = mutableListOf<String>()
        override fun availableDistributors() = listOf(PushDistributorInfo("embedded", "Embedded", true))
        override fun defaultDistributorId() = "embedded"
        override fun register(distributor: PushDistributorInfo, vapidPublicKey: String, instance: PushInstance) {
            registered += instance.value
        }
        override fun unregister(instance: PushInstance) { unregistered += instance.value }
    }

    private companion object {
        val Host = NodePeerIdentity("paired-host")
        val Endpoint = WebPushSubscriptionRequest("https://push.example/endpoint", "p256dh", "auth")
    }
}
