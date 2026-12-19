package ca.oculair.baken.data.pairing.composition

import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.objectverbs.binding.withDevicePins
import ca.oculair.baken.data.pairing.BackendConfigSink
import ca.oculair.baken.data.pairing.PairLink
import ca.oculair.baken.data.pairing.PairedHost
import ca.oculair.baken.data.pairing.PairedHostStore
import ca.oculair.baken.data.pairing.PairingError
import ca.oculair.baken.data.pairing.PairingFlow
import ca.oculair.baken.data.pairing.PairingRedeemer
import ca.oculair.baken.data.pairing.PairingState
import ca.oculair.baken.data.pairing.QrEncoder
import ca.oculair.baken.data.pairing.RedeemOutcome
import ca.oculair.baken.data.pairing.SettingsPairedHostStore
import ca.oculair.baken.data.pairing.confirmed.ConfirmedHostSession
import ca.oculair.baken.data.repository.CachedSettingsRepository
import ca.oculair.baken.data.repository.SettingsBackendCacheClearResult
import ca.oculair.baken.data.repository.SettingsBackendCacheClearer
import ca.oculair.baken.data.storage.InMemorySecureSettingsStore
import ca.oculair.baken.data.storage.MutableSettingsPreferencesEditor
import ca.oculair.baken.data.storage.SettingsPreferencesSnapshot
import ca.oculair.baken.data.storage.SettingsPreferencesStore
import ca.oculair.baken.data.transport.identity.TransportPeerId
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

class ConfirmedPairingTest {
    private val host = "ab".repeat(32)
    private val other = "ab".repeat(31) + "cd"
    private val hostPeer = TransportPeerId(host)
    private val otherPeer = TransportPeerId(other)
    private val device = TransportPeerId("local-1")
    private val nextDevice = TransportPeerId("local-2")

    @Test
    fun separateCardsShareOnlySuccessfulReceiptsForTheExactSigner() = runTest {
        val ports = Ports()
        val receipts = ports.confirmedHosts.observe(device)
        ports.result = { PairedHost(it, "$it@fixture:1") }
        val first = PairingComposition(ports).joinFlow()
        first.submit(code(host))
        assertTrue(receipts.first().isEmpty())
        assertIs<PairingState.Paired>(first.confirm())
        val original = receipts.first().getValue(hostPeer)
        assertEquals(hostPeer, original.nodeId)
        assertEquals("$host@fixture:1", original.dialAddress)
        assertTrue(ports.confirmedHosts.observe(TransportPeerId("LOCAL-1")).first().isEmpty())

        val second = PairingComposition(ports).joinFlow()
        second.submit(code(other))
        assertIs<PairingState.Paired>(second.confirm())
        second.submit(code(host))
        assertIs<PairingState.Paired>(second.confirm())
        val latest = receipts.first()
        assertEquals(setOf(hostPeer, otherPeer), latest.keys)
        val primary = latest.getValue(hostPeer)
        val target = latest.getValue(otherPeer)
        assertNotSame(original, primary)
        assertTrue(ports.confirmedHosts.isCurrent(device, primary, target))
        assertFalse(ports.confirmedHosts.isCurrent(device, primary, primary))
        assertFalse(ports.confirmedHosts.isCurrent(device, original, target))
        assertFalse(ports.confirmedHosts.isCurrent(nextDevice, primary, target))
        ports.confirmedHosts.forget(hostPeer)
        assertFalse(ports.confirmedHosts.isCurrent(device, primary, target))
        assertSame(target, receipts.first().values.single())
        ports.identity = 2
        assertEquals("local-2", PairingComposition(ports).selfNodeId())
        assertTrue(receipts.first().isEmpty())
        assertTrue(ports.confirmedHosts.observe(nextDevice).first().isEmpty())
    }

    @Test
    fun forgetDuringRedemptionAndClearDuringSaveFenceUnpublishedHosts() = runTest {
        val ports = Ports()
        val receipts = ports.confirmedHosts.observe(device)
        val flow = PairingComposition(ports).joinFlow()
        val redeem = PendingSave()
        ports.onRedeem = redeem::hold
        flow.submit(code(host))
        val forgotten = async { flow.confirm() }
        redeem.entered.await()
        ports.confirmedHosts.forget(hostPeer)
        redeem.done.complete(false)
        assertEquals(PairingState.Failed(PairingError.SAVE_FAILED), forgotten.await())
        assertTrue(ports.saved.isEmpty())
        assertTrue(receipts.first().isEmpty())

        ports.onRedeem = {}
        val save = PendingSave()
        ports.onSave = save::hold
        flow.submit(code(host))
        val cleared = async { flow.confirm() }
        save.entered.await()
        ports.confirmedHosts.clear()
        save.done.complete(false)
        assertEquals(PairingState.Idle, cleared.await())
        assertTrue(receipts.first().isEmpty())
    }

    @Test
    fun laterCardWinsEvenWhenTheEarlierWriteReturnsAfterItsReplacement() = runTest {
        val ports = Ports()
        val save = PendingSave()
        ports.onSave = save::hold
        val old = PairingComposition(ports).joinFlow()
        old.submit(code(host))
        val pending = async { old.confirm() }
        save.entered.await()
        val receipts = ports.confirmedHosts.observe(device)
        assertTrue(receipts.first().isEmpty())
        ports.onSave = {}
        val next = PairingComposition(ports).joinFlow()
        next.submit(code(host))
        assertIs<PairingState.Paired>(next.confirm())
        val latest = receipts.first().getValue(hostPeer)
        save.done.complete(false)
        assertEquals(PairingState.Idle, pending.await())
        assertSame(latest, receipts.first().getValue(hostPeer))
    }

    @Test
    fun failedSaveAndDeviceReplacementCannotLeaveReceiptsForThePreviousKey() = runTest {
        val ports = Ports()
        val flow = PairingComposition(ports).joinFlow()
        val original = ports.confirmedHosts.observe(device)
        ports.onSave = { error("storage failure") }
        flow.submit(code(host))
        assertEquals(PairingState.Failed(PairingError.SAVE_FAILED), flow.confirm())
        assertTrue(original.first().isEmpty())
        ports.onSave = {}
        flow.submit(code(host))
        assertIs<PairingState.Paired>(flow.confirm())
        assertEquals(setOf(hostPeer), original.first().keys)
        ports.identity = 2
        flow.submit(code(other))
        assertIs<PairingState.Paired>(flow.confirm())
        assertTrue(original.first().isEmpty())
        assertEquals(setOf(otherPeer), ports.confirmedHosts.observe(nextDevice).first().keys)

        ports.identity = 3
        ports.onRedeem = { error("unreachable") }
        flow.submit(code(host))
        assertTrue(assertIs<PairingState.Failed>(flow.confirm()).retryable)
        assertTrue(ports.confirmedHosts.observe(nextDevice).first().isEmpty())
    }

    @Test
    fun savedSettingsCannotManufactureOrResurrectConfirmations() = runTest {
        val storage = InMemorySecureSettingsStore().withDevicePins()
        val settings = CachedSettingsRepository(Preferences, storage)
        val ports = Ports(SettingsPairedHostStore(settings), settings.confirmedHosts)
        val flow = PairingComposition(ports).joinFlow()
        val receipts = settings.confirmedHosts.observe(device)
        val row = LettaConfig("configured", LettaConfig.Mode.SELF_HOSTED, "iroh://$host")
        settings.saveConfig(row)
        assertTrue(receipts.first().isEmpty())
        flow.submit(code(host))
        assertIs<PairingState.Paired>(flow.confirm())
        assertEquals(setOf(hostPeer), receipts.first().keys)
        val reopened = CachedSettingsRepository(Preferences, storage)
        assertEquals(row, reopened.configs.value.single())
        assertTrue(reopened.confirmedHosts.observe(device).first().isEmpty())

        settings.saveConfig(row.copy(serverUrl = "iroh://$other"))
        assertTrue(receipts.first().isEmpty())
        flow.submit(code(other))
        assertIs<PairingState.Paired>(flow.confirm())
        assertEquals(setOf(otherPeer), receipts.first().keys)
        settings.deleteConfig(row.id)
        assertTrue(receipts.first().isEmpty())
    }

    @Test
    fun confirmationBindsTheFullNodeAndItsDialAddress() = runTest {
        val ports = Ports()
        val flow = PairingComposition(ports).joinFlow()
        for (mismatch in listOf(PairedHost(other, other), PairedHost(host, other), PairedHost(host, "malformed"))) {
            ports.result = { mismatch }
            assertIs<PairingState.ConfirmHost>(flow.submit(code(host)))
            assertEquals(PairingState.Failed(PairingError.HOST_MISMATCH), flow.confirm())
        }
        assertTrue(ports.saved.isEmpty())
        assertTrue(ports.confirmedHosts.observe(device).first().isEmpty())
    }

    @Test
    fun identityChangeAtEitherBoundaryCannotProduceAConfirmedPairing() = runTest {
        val ports = Ports()
        val flow = PairingComposition(ports).joinFlow()
        ports.onRedeem = { ports.identity = 2 }
        flow.submit(code(host))
        assertEquals(PairingState.Failed(PairingError.SAVE_FAILED), flow.confirm())
        assertTrue(ports.saved.isEmpty())
        ports.onRedeem = {}
        ports.onSave = { ports.identity = 3 }
        flow.submit(code(host))
        assertEquals(PairingState.Idle, flow.confirm())
        assertEquals(1, ports.saved.size)
        ports.onSave = {}
        flow.submit(code(other))
        assertEquals(other, assertIs<PairingState.Paired>(flow.confirm()).host.nodeId)
    }

    @Test
    fun lateStorageSuccessOrFailureCannotCompleteANewerAttemptForTheSameHost() = runTest {
        for (failure in listOf(false, true)) {
            val ports = Ports()
            val flow = PairingComposition(ports).joinFlow()
            val first = PendingSave()
            val second = PendingSave()
            // Finish the old write after the new attempt starts, even though dismissal cancels its child.
            ports.onSave = { withContext(NonCancellable) { first.hold() } }
            flow.submit(code(host))
            val old = async { flow.confirm() }
            first.entered.await()
            flow.cancel()
            assertEquals(PairingState.Idle, flow.state.value)

            ports.onSave = second::hold
            flow.submit(code(host))
            val recent = async { flow.confirm() }
            second.entered.await()
            val verifying = assertIs<PairingState.Pairing>(flow.state.value)
            first.done.complete(failure)
            assertSame(verifying, old.await())
            assertSame(verifying, flow.state.value)
            second.done.complete(false)
            assertEquals(host, assertIs<PairingState.Paired>(recent.await()).host.nodeId)
        }
    }

    @Test
    fun cancellingOrReselectingDuringAFencedSaveLeavesTheHostSavedButInactiveAndShowsIdle() = runTest {
        for (reselect in listOf(false, true)) {
            val ports = Ports()
            val previous = PairedHost(other, other)
            ports.active += previous
            val save = PendingSave()
            // A blocking platform write that cancellation cannot interrupt.
            ports.onSave = { withContext(NonCancellable) { save.hold() } }
            val flow = PairingComposition(ports).joinFlow()
            flow.submit(code(host))
            val confirmation = async { flow.confirm() }
            save.entered.await()
            if (reselect) flow.expectNearbyHost(otherPeer) else flow.cancel()
            assertEquals(PairingState.Idle, flow.state.value)

            save.done.complete(false)
            assertEquals(PairingState.Idle, confirmation.await())
            assertEquals(PairingState.Idle, flow.state.value)
            assertEquals(listOf(PairedHost(host, host)), ports.saved)
            assertEquals(listOf(previous), ports.active)
            assertTrue(ports.confirmedHosts.observe(device).first().isEmpty())
        }
    }

    @Test
    fun aCancelThatArrivesWithTheFencedSwitchCannotHideTheNowActiveHost() = runTest {
        val ports = Ports()
        val flow = PairingComposition(ports).joinFlow()
        ports.onSwitch = { flow.cancel() }
        flow.submit(code(host))
        assertEquals(host, assertIs<PairingState.Paired>(flow.confirm()).host.nodeId)
        assertEquals(listOf(PairedHost(host, host)), ports.active)
        assertEquals(setOf(hostPeer), ports.confirmedHosts.observe(device).first().keys)
    }

    @Test
    fun aStartedSingleStepSaveStaysTheCommitPointWithAReceipt() = runTest {
        val save = PendingSave()
        val written = mutableListOf<PairedHost>()
        val ports = Ports(
            PairedHostStore { host ->
                save.hold()
                written += host
            },
        )
        val flow = PairingComposition(ports).joinFlow()
        flow.submit(code(host))
        val confirmation = async { flow.confirm() }
        save.entered.await()
        flow.cancel()
        flow.expectNearbyHost(otherPeer)
        assertIs<PairingState.Pairing>(flow.state.value)

        save.done.complete(false)
        assertEquals(host, assertIs<PairingState.Paired>(confirmation.await()).host.nodeId)
        assertEquals(listOf(PairedHost(host, host)), written)
        assertEquals(setOf(hostPeer), ports.confirmedHosts.observe(device).first().keys)
    }

    @Test
    fun cancellingAQueuedPairingReleasesItsCallerWithoutWaitingForAnotherSave() = runTest {
        val sink = SavingSink()
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            SettingsPairedHostStore(sink).saveAndActivate(PairedHost(host, host))
        }
        try {
            sink.entered.await()
            val flow = PairingFlow(
                redeemer = { invite, _ -> RedeemOutcome.Paired(PairedHost(invite.nodeId, invite.nodeId), false) },
                store = SettingsPairedHostStore(sink),
                deviceName = "fixture",
                nowMs = { 1_000L },
            )
            flow.submit(code(other))
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { flow.confirm() }
            assertIs<PairingState.Pairing>(flow.state.value)
            flow.cancel()
            assertEquals(PairingState.Idle, withTimeout(1.seconds) { waiting.await() })
        } finally {
            sink.release.complete(Unit)
            first.join()
        }
        assertEquals(listOf("iroh://$host"), sink.saved.map { it.serverUrl })
        assertEquals(listOf(sink.saved.single().id), sink.activations)
    }

    @Test
    fun aCommittedSaveCannotActivateAfterDismissalOrSignerReplacement() = runTest {
        for (dismiss in listOf(false, true)) {
            val sink = SavingSink()
            val ports = Ports(SettingsPairedHostStore(sink))
            val flow = PairingComposition(ports).joinFlow()
            flow.submit(code(host))
            val confirmation = async { flow.confirm() }
            sink.entered.await()
            if (dismiss) flow.reset() else ports.identity = 2
            sink.release.complete(Unit)
            assertEquals(PairingState.Idle, confirmation.await())
            assertEquals(listOf("iroh://$host"), sink.saved.map { it.serverUrl })
            assertTrue(sink.activations.isEmpty())
        }
    }

    @Test
    fun cancellationDuringCacheCleanupKeepsThePreviousHostActiveAcrossRestarts() = runTest {
        val storage = InMemorySecureSettingsStore().withDevicePins()
        val previous = LettaConfig("previous", LettaConfig.Mode.SELF_HOSTED, "iroh://$other")
        CachedSettingsRepository(Preferences, storage).saveConfig(previous)
        val saveCleanup = BlockedCleanup()
        val settings = CachedSettingsRepository(Preferences, storage, clearBackendScopedCaches = saveCleanup)
        val flow = PairingComposition(Ports(SettingsPairedHostStore(settings))).joinFlow()
        flow.submit(code(host))
        val confirmation = async { flow.confirm() }
        saveCleanup.entered.await()
        flow.cancel()
        saveCleanup.release.complete(Unit)
        assertEquals(PairingState.Idle, confirmation.await())
        assertEquals(previous, settings.activeConfig.value)

        // Saving the row happened before cleanup. A later explicit selection has its own cancellation boundary.
        val selectionCleanup = BlockedCleanup()
        val reopened = CachedSettingsRepository(Preferences, storage, clearBackendScopedCaches = selectionCleanup)
        assertEquals(previous, reopened.activeConfig.value)
        val saved = reopened.configs.value.single { it.serverUrl == "iroh://$host" }
        val switching = launch { reopened.setActiveConfigId(saved.id) }
        selectionCleanup.entered.await()
        switching.cancel()
        selectionCleanup.release.complete(Unit)
        switching.join()
        assertTrue(switching.isCancelled)
        assertEquals(previous, reopened.activeConfig.value)
        assertEquals(previous, CachedSettingsRepository(Preferences, storage).activeConfig.value)
    }

    @Test
    fun callerCancellationSurvivesANonCancellableSave() = runTest {
        val ports = Ports()
        val flow = PairingComposition(ports).joinFlow()
        val save = PendingSave()
        ports.onSave = { withContext(NonCancellable) { save.hold() } }
        flow.submit(code(host))
        val caller = launch { flow.confirm() }
        save.entered.await()
        caller.cancel()
        save.done.complete(false)
        caller.join()
        assertTrue(caller.isCancelled)
        assertEquals(PairingState.Idle, flow.state.value)
        assertTrue(ports.confirmedHosts.observe(device).first().isEmpty())
    }

    @Test
    fun cancellingTheOldRedemptionDoesNotDiscardANewerPrompt() = runTest {
        val ports = Ports()
        val flow = PairingComposition(ports).joinFlow()
        val started = CompletableDeferred<Unit>()
        ports.onRedeem = {
            started.complete(Unit)
            awaitCancellation()
        }
        flow.submit(code(host))
        val old = launch { flow.confirm() }
        started.await()
        flow.reset()
        val prompt = flow.submit(code(other))
        old.cancelAndJoin()
        assertSame(prompt, flow.state.value)
        ports.onRedeem = {}
        assertEquals(other, assertIs<PairingState.Paired>(flow.confirm()).host.nodeId)
        assertEquals(listOf(PairedHost(other, other)), ports.saved)
    }

    @Test
    fun retryUsesTheKeyActuallyPresentedOnTheNewDial() = runTest {
        val ports = Ports()
        val flow = PairingComposition(ports).joinFlow()
        ports.onRedeem = { error("unreachable") }
        flow.submit(code(host))
        assertTrue(assertIs<PairingState.Failed>(flow.confirm()).retryable)
        ports.identity = 2
        ports.onRedeem = {}
        assertIs<PairingState.Paired>(flow.retry())
        assertEquals(listOf(PairedHost(host, host)), ports.saved)
        assertTrue(ports.confirmedHosts.observe(device).first().isEmpty())
        assertEquals(setOf(hostPeer), ports.confirmedHosts.observe(nextDevice).first().keys)
    }

    private class PendingSave {
        val entered = CompletableDeferred<Unit>()
        val done = CompletableDeferred<Boolean>()

        suspend fun hold() {
            entered.complete(Unit)
            check(!done.await()) { "storage failed" }
        }
    }

    private object Preferences : SettingsPreferencesStore {
        override val snapshots = emptyFlow<SettingsPreferencesSnapshot>()
        override suspend fun edit(block: suspend (MutableSettingsPreferencesEditor) -> Unit) = error("unexpected edit")
        override suspend fun clearAll() = error("unexpected reset")
    }

    private class BlockedCleanup : SettingsBackendCacheClearer {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        override suspend fun clearAll() = withContext(NonCancellable) {
            entered.complete(Unit)
            release.await()
            SettingsBackendCacheClearResult(successes = 1, failedCacheNames = emptyList())
        }
    }

    private class SavingSink : BackendConfigSink {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val saved = mutableListOf<LettaConfig>()
        val activations = mutableListOf<String>()

        override fun currentConfigs() = saved.toList()

        override suspend fun save(config: LettaConfig) = withContext(NonCancellable) {
            entered.complete(Unit)
            release.await()
            saved += config
        }

        override suspend fun activate(configId: String) {
            activations += configId
        }
    }

    private class Ports(
        store: PairedHostStore? = null,
        override val confirmedHosts: ConfirmedHostSession = ConfirmedHostSession(),
    ) : PairingPorts, PairingNetwork {
        var identity: Byte = 1
        var result: (String) -> PairedHost = { PairedHost(it, it) }
        var onRedeem: suspend () -> Unit = {}
        var onSave: suspend () -> Unit = {}
        val saved = mutableListOf<PairedHost>()

        override val deviceName = "fixture"
        override val network: PairingNetwork get() = this
        val active = mutableListOf<PairedHost>()
        var onSwitch: () -> Unit = {}

        /** Shaped like the desktop and web stores: the save can be withdrawn, only the switch commits. */
        override val hostStore = store ?: object : PairedHostStore {
            override suspend fun saveAndActivate(host: PairedHost) = saveInactive(host).invoke()

            override suspend fun saveInactive(host: PairedHost): () -> Unit {
                onSave()
                saved += host
                return {
                    onSwitch()
                    active += host
                }
            }
        }
        override val adminRpc = null
        override val qrEncoder: QrEncoder get() = error("unused")

        override fun nowMs(): Long = 1_000L

        override suspend fun loadIdentityKey() = byteArrayOf(identity)

        override fun nodeIdOf(secretKey: ByteArray) = "local-${secretKey.single()}"

        override fun redeemer(identityKey: suspend () -> ByteArray) = PairingRedeemer { invite, _ ->
            identityKey()
            onRedeem()
            RedeemOutcome.Paired(result(invite.nodeId), alreadyPaired = false)
        }
    }
}

@OptIn(ExperimentalEncodingApi::class)
private fun code(node: String): String {
    val body = """{"version":1,"node_id":"$node","signed_secret":"invite:fixture","expires_at_ms":100000,"signature":"s"}"""
    val qr = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(body.encodeToByteArray())
    return PairLink("letta-qr-v1.$qr", null).encode()
}
