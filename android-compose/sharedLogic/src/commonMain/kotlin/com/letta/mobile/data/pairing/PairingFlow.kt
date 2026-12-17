package com.letta.mobile.data.pairing

import com.letta.mobile.data.pairing.confirmed.ConfirmedHost
import com.letta.mobile.data.pairing.confirmed.ConfirmedHostSession
import com.letta.mobile.data.pairing.confirmed.ConfirmedHostSession.Attempt
import com.letta.mobile.data.transport.identity.TransportPeerId
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Every way pairing can fail, as the user should hear it.
 * Never carries the secret, the raw QR value, or server error text.
 */
enum class PairingError {
    NOT_A_PAIRING_CODE,
    UNSUPPORTED_VERSION,
    MALFORMED,
    EXPIRED,
    HOST_UNREACHABLE,

    /** The link's dial address names a different host than the signed envelope. */
    HOST_MISMATCH,

    /** Unknown, already used, or revoked invite. */
    INVITE_INVALID,
    DENIED,
    RATE_LIMITED,

    /** Paired, but the host could not be saved on this device. */
    SAVE_FAILED,

    /** The invite is for a different device than the one selected in the nearby list. */
    SELECTION_MISMATCH,
}

/** A host this device is paired with; [serverUrl] is what the session layer dials. */
data class PairedHost(val nodeId: String, val dialAddress: String) {
    val serverUrl: String get() = "iroh://$dialAddress"
}

/** Result of presenting an invite to its host. */
sealed interface RedeemOutcome {
    /** [alreadyPaired]: this device was paired before; the invite was left unused. */
    data class Paired(val host: PairedHost, val alreadyPaired: Boolean) : RedeemOutcome {
        /** A composition can bind its own fresh receipt to the device that actually authenticated. */
        internal var deviceIsCurrent: (suspend (Attempt) -> Boolean)? = null
        internal var receipt: ConfirmedHost? = null
    }

    data class Failed(val error: PairingError) : RedeemOutcome
}

/**
 * Platform port: dial [ScannedInvite.nodeId] with this device's PERSISTENT Iroh
 * identity and present the invite in the auth frame. The binding the host
 * records is this device's NodeId, so the identity must be the same one the
 * chat session dials with afterwards.
 */
fun interface PairingRedeemer {
    suspend fun redeem(invite: ScannedInvite, deviceName: String): RedeemOutcome
}

/** Platform port: persist the host (secure settings) and make it the active backend. */
fun interface PairedHostStore {
    suspend fun saveAndActivate(host: PairedHost)

    /**
     * A fenced store overrides this: persist [host]'s config without making it the active backend and
     * return the non-suspending switch that does. Pairing runs that switch only while the attempt is
     * still current, together with its last check, so a cancelled or replaced attempt can leave a saved
     * config behind but never an active one. Null, the default, marks a single-step store, for which a
     * started [saveAndActivate] is the commit point.
     */
    suspend fun saveInactive(host: PairedHost): (() -> Unit)? = null
}

/** Human-checkable host ids: first and last six characters, never the whole key in primary UI. */
object HostIds {
    private const val EDGE_CHARS = 6

    fun short(nodeId: String): String =
        if (nodeId.length <= EDGE_CHARS * 2) nodeId else "${nodeId.take(EDGE_CHARS)}…${nodeId.takeLast(EDGE_CHARS)}"
}

sealed interface PairingState {
    data object Idle : PairingState

    /**
     * A valid code was read but NOTHING has been dialled yet: the user
     * must confirm "Connect to <host>?" first. Every entry — camera, paste, and
     * especially meridian:// / letta:// deep links — stops here.
     */
    data class ConfirmHost(val nodeId: String, val expiresAtMs: Long) : PairingState {
        val hostShortId: String get() = HostIds.short(nodeId)
    }

    /** Verifying with the host; [hostFingerprint] lets the user compare with the inviter's screen. */
    data class Pairing(val hostFingerprint: String) : PairingState

    /** [deviceName] is the name this device registered with the host. */
    data class Paired(val host: PairedHost, val alreadyPaired: Boolean, val deviceName: String = "") : PairingState

    /** [retryable]: the same (unused) code can be tried again — only when the host was unreachable. */
    data class Failed(val error: PairingError, val retryable: Boolean = false) : PairingState
}

/**
 * The scan -> confirm -> pair -> persist -> connect state machine shared by
 * Android and desktop (trust prompt). Platforms
 * only supply the scanned text (camera, deep link, paste) and bind the two
 * ports; on [PairingState.Paired] they open chat on the now-active host.
 *
 * Order matters for safety: format and expiry are checked locally first (no
 * network for a stale or foreign code); the user confirms the host before any
 * dial; the host is persisted only after it accepted the invite; nothing
 * secret is kept — the invite is one-time and the device authenticates by
 * NodeId from then on. A cancelled write may leave a saved config but cannot confirm a pairing.
 */
class PairingFlow(
    private val redeemer: PairingRedeemer,
    private val store: PairedHostStore,
    private val deviceName: String,
    private val nowMs: () -> Long,
    private val verifyTimeoutMs: Long = VERIFY_TIMEOUT_MS,
) {
    private val _state = MutableStateFlow<PairingState>(PairingState.Idle)
    val state: StateFlow<PairingState> = _state.asStateFlow()

    /** The parsed invite awaiting confirmation, or kept for a retry after an unreachable host. */
    private var candidate: ScannedInvite? = null
    private var expectedHost: TransportPeerId? = null

    /** Pin the selected identity independently of the scan. A new selection invalidates a prior prompt or retry. */
    fun expectNearbyHost(peer: TransportPeerId?) {
        if (expectedHost != peer) cancel()
        synchronized(lock) { expectedHost = peer }
    }

    private val lock = SynchronizedObject()
    private var verification: Job? = null

    /** Installed by the shared composition. A standalone flow cannot publish host confirmations. */
    internal var confirmedHosts: ConfirmedHostSession? = null

    /**
     * True from the commit point until the attempt settles. For a single-step store the commit point is
     * the start of its save, which nothing can withdraw; for a fenced store (see [PairedHostStore.saveInactive]) it is the switch
     * to the saved host. The host has already recorded this device, so cancelling or changing the nearby
     * selection then must not show [PairingState.Idle] or let a new code in while the old host still
     * becomes active and [PairingState.Paired]. Before a fenced switch the attempt can still be
     * withdrawn: it may leave a saved config, but never an active one.
     */
    private var committing = false

    /**
     * Handle one scanned/opened/pasted value: parse and check expiry locally, then
     * stop at [PairingState.ConfirmHost]. Ignored while a code is being confirmed
     * or verified.
     */
    fun submit(raw: String): PairingState = synchronized(lock) {
        val current = _state.value
        if (current is PairingState.ConfirmHost || current is PairingState.Pairing) return@synchronized current
        val invite = when (val parsed = ScannedInviteParser.parse(raw)) {
            is ParsedInvite.Invalid -> return@synchronized fail(parsed.error.toPairingError())
            is ParsedInvite.Valid -> parsed.invite
        }
        val expected = expectedHost
        when {
            expected != null && !invite.nodeId.equals(expected.value, ignoreCase = true) ->
                fail(PairingError.SELECTION_MISMATCH)
            isExpired(invite) -> fail(PairingError.EXPIRED)
            else -> {
                candidate = invite
                PairingState.ConfirmHost(invite.nodeId, invite.expiresAtMs).also { _state.value = it }
            }
        }
    }

    /** "Connect": dial the confirmed host and redeem. No-op unless a host is awaiting confirmation. */
    suspend fun confirm(): PairingState = verify(retry = false)

    /** "Retry" after an unreachable host: dial the same, still unused, code again. */
    suspend fun retry(): PairingState = verify(retry = true)

    /**
     * Withdraw this attempt before cancelling its work. An already committed write cannot be undone,
     * so a cancel is ignored once the attempt has committed; that attempt ends as Paired, Idle or
     * SAVE_FAILED.
     */
    fun cancel() {
        val work = synchronized(lock) {
            if (committing) return@synchronized null
            val pending = verification
            verification = null
            clear()
            pending
        }
        // Cancellation handlers can run synchronously. Never call them under the state lock.
        work?.cancel()
    }

    /** Back to idle, e.g. "Scan again". */
    fun reset() = cancel()

    private fun clear() {
        candidate = null
        _state.value = PairingState.Idle
    }

    /** The state object's identity distinguishes two attempts even with the same host and fingerprint. */
    private fun begin(retry: Boolean): Triple<ScannedInvite, PairingState.Pairing, Attempt?>? = synchronized(lock) {
        val state = _state.value
        val ready = if (retry) state is PairingState.Failed && state.retryable else state is PairingState.ConfirmHost
        if (!ready) return@synchronized null
        val invite = checkNotNull(candidate)
        if (isExpired(invite)) {
            fail(PairingError.EXPIRED)
            return@synchronized null
        }
        val attempt = confirmedHosts?.begin(TransportPeerId(invite.nodeId))
        val mine = PairingState.Pairing(invite.hostFingerprint)
        _state.value = mine
        Triple(invite, mine, attempt)
    }

    private suspend fun verify(retry: Boolean): PairingState {
        val (invite, mine, attempt) = begin(retry) ?: return _state.value
        return try {
            coroutineScope {
                val work = coroutineContext.job
                synchronized(lock) { if (_state.value === mine) verification = work }
                try {
                    if (_state.value === mine) redeemAndSave(invite, mine, attempt) else _state.value
                } finally {
                    synchronized(lock) { if (verification === work) verification = null }
                }
            }
        } catch (cancelled: CancellationException) {
            val dismissed = synchronized(lock) {
                val stale = _state.value !== mine
                if (!stale) clear()
                stale
            }
            // Dismissing a pairing cancels only its child. Cancellation of the caller still propagates.
            currentCoroutineContext().ensureActive()
            if (!dismissed) throw cancelled
            _state.value
        } finally {
            attempt?.close()
        }
    }

    private suspend fun redeemAndSave(
        invite: ScannedInvite,
        mine: PairingState.Pairing,
        attempt: Attempt?,
    ): PairingState {
        currentCoroutineContext().ensureActive()
        val outcome = redeemer.redeemSafely(invite, deviceName, verifyTimeoutMs)
        currentCoroutineContext().ensureActive()
        if (_state.value !== mine) return _state.value
        return when (outcome) {
            is RedeemOutcome.Failed -> finish(mine) {
                fail(outcome.error, retryable = outcome.error == PairingError.HOST_UNREACHABLE)
            }
            is RedeemOutcome.Paired -> persist(outcome, mine, attempt)
        }
    }

    private fun isExpired(invite: ScannedInvite) = nowMs() >= invite.expiresAtMs + CLOCK_SKEW_ALLOWANCE_MS

    private suspend fun persist(
        outcome: RedeemOutcome.Paired,
        mine: PairingState.Pairing,
        attempt: Attempt?,
    ): PairingState {
        suspend fun current() = attempt == null || outcome.deviceIsCurrent?.invoke(attempt) == true
        return try {
            val activated = store.saveForAttempt(
                outcome.host,
                owns = { _state.value === mine && current() && _state.value === mine },
                // Checked and committed in one step, so a cancel lands either before the switch or not at all.
                commit = { switch ->
                    synchronized(lock) {
                        val current = _state.value === mine
                        // Mark the commit before switching: a cancel raised by the switch itself must be ignored.
                        if (current) {
                            committing = true
                            switch()
                        }
                        current
                    }
                },
            )
            currentCoroutineContext().ensureActive()
            if (_state.value !== mine) return _state.value
            val sameDevice = activated && current()
            currentCoroutineContext().ensureActive()
            finish(mine) {
                candidate = null
                val state = settledState(outcome, attempt, sameDevice, deviceName)
                // Receipt observers can dismiss the card synchronously.
                if (_state.value === mine) state.also { _state.value = it } else _state.value
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            finish(mine) { fail(PairingError.SAVE_FAILED) }
        } finally {
            synchronized(lock) { committing = false }
        }
    }

    private fun finish(mine: PairingState.Pairing, settle: () -> PairingState): PairingState = synchronized(lock) {
        if (_state.value === mine) settle() else _state.value
    }

    private fun fail(error: PairingError, retryable: Boolean = false): PairingState {
        if (!retryable) candidate = null
        return PairingState.Failed(error, retryable).also { _state.value = it }
    }

    companion object {
        /**
         * Bounded client clock-skew allowance (protocol §6.2 / §11): a phone
         * whose clock runs slightly fast is not told a fresh code expired. The
         * host's expiry check is authoritative either way.
         */
        const val CLOCK_SKEW_ALLOWANCE_MS = 30_000L

        /** Verifying gives up after this long and reports the host unreachable ( design: ~15 s). */
        const val VERIFY_TIMEOUT_MS = 15_000L
    }
}

/**
 * Paired only when the same device saved the host and the attempt's receipt, if it has one, is confirmed now.
 * Otherwise a replacement identity, a later attempt or a removal invalidated the write.
 */
private fun settledState(
    outcome: RedeemOutcome.Paired,
    attempt: Attempt?,
    sameDevice: Boolean,
    deviceName: String,
): PairingState =
    if (sameDevice && (attempt == null || attempt.confirm(checkNotNull(outcome.receipt)))) {
        PairingState.Paired(outcome.host, outcome.alreadyPaired, deviceName)
    } else {
        PairingState.Idle
    }

/** Any failure other than cancellation, or no answer within [timeoutMs], means the host was unreachable. */
private suspend fun PairingRedeemer.redeemSafely(
    invite: ScannedInvite,
    deviceName: String,
    timeoutMs: Long,
): RedeemOutcome = try {
    withTimeoutOrNull(timeoutMs) { redeem(invite, deviceName) } ?: RedeemOutcome.Failed(PairingError.HOST_UNREACHABLE)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    RedeemOutcome.Failed(PairingError.HOST_UNREACHABLE)
}

private fun InviteFormatError.toPairingError(): PairingError = when (this) {
    InviteFormatError.NOT_A_PAIRING_CODE -> PairingError.NOT_A_PAIRING_CODE
    InviteFormatError.UNSUPPORTED_VERSION -> PairingError.UNSUPPORTED_VERSION
    InviteFormatError.MALFORMED -> PairingError.MALFORMED
}
