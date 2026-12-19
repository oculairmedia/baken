package ca.oculair.baken.data.secrets.host

import ca.oculair.baken.data.secrets.request.SecretFailureReason
import ca.oculair.baken.data.secrets.request.SecretRequestDetails
import ca.oculair.baken.data.secrets.request.SecretRequestEvent
import ca.oculair.baken.data.secrets.request.SecretRequestTarget
import ca.oculair.baken.plugin.keystore.KeystoreCapability
import ca.oculair.baken.plugin.keystore.KeystoreError
import ca.oculair.baken.plugin.keystore.KeystoreErrorCode
import ca.oculair.baken.plugin.keystore.KeystoreProvider
import ca.oculair.baken.plugin.keystore.KeystoreProviderId
import ca.oculair.baken.plugin.keystore.KeystoreResult
import ca.oculair.baken.plugin.keystore.PutOptions
import ca.oculair.baken.plugin.keystore.SecretField
import ca.oculair.baken.plugin.keystore.SecretPath
import ca.oculair.baken.plugin.keystore.SecretRef
import ca.oculair.baken.plugin.keystore.SecretScope
import ca.oculair.baken.plugin.keystore.SecretValue
import ca.oculair.baken.plugin.keystore.WriteMode
import ca.oculair.baken.plugin.keystore.valueOrNull
import kotlinx.coroutines.CancellationException

/**
 * Writes one submitted value to its fixed target so that either the verified value is stored or
 * nothing new is left behind:
 *
 * - An existing slot is replaced only when the request said so when it was made
 *   ([SecretRequestDetails.replacesExisting], found by [holdsValue]); its previous value is held
 *   (host memory only) to restore it if the read-back does not match, then wiped. A slot that
 *   appeared after the request was made is refused with [SecretFailureReason.TARGET_CHANGED].
 * - A missing slot is created only when the provider can list and the listing proves the whole
 *   item is absent, so undoing the write is deleting the item. A missing slot in an existing (or
 *   unprovable) item is refused with [SecretFailureReason.TARGET_NOT_WRITABLE]: keystore v1 has no
 *   field delete, so a failed verification there could not be undone.
 * - After every write the slot is read back and compared in constant time; a mismatch undoes the
 *   write ([SecretFailureReason.VERIFY_FAILED], or [SecretFailureReason.ROLLBACK_FAILED] when the
 *   undo fails too).
 *
 * Every provider error maps to a fixed reason; diagnostics and exception messages are dropped.
 * A provider that throws is treated as [KeystoreError.Internal]. The caller owns and wipes the value.
 */
internal class SecretVaultWriter(private val provider: KeystoreProvider) {
    /**
     * Whether [target] holds a value now: read when a request is created so the person can be told
     * it replaces one. Any failure (or a malformed target) answers false, the safe side: such a
     * request may then never replace a value. The value read is wiped at once.
     */
    suspend fun holdsValue(target: SecretRequestTarget): Boolean {
        val ref = refOf(target)
        if (ref.problemFor(provider.describe().id) != null) return false
        val found = guarded { provider.get(ref) }.valueOrNull() ?: return false
        found.wipe()
        return true
    }

    /**
     * Writes [value] to the request's fixed target; answers the event that settles the request.
     * An existing value is replaced only when [details] says the request [SecretRequestDetails.replacesExisting].
     */
    suspend fun write(details: SecretRequestDetails, value: SecretValue): SecretRequestEvent {
        val ref = refOf(details.target)
        if (ref.problemFor(provider.describe().id) != null) return fail(SecretFailureReason.TARGET_NOT_WRITABLE)
        return when (val prior = guarded { provider.get(ref) }) {
            is KeystoreResult.Success -> try {
                if (details.replacesExisting) replace(ref, value, prior.value) else fail(SecretFailureReason.TARGET_CHANGED)
            } finally {
                prior.value.wipe()
            }
            is KeystoreResult.Failure -> if (prior.error is KeystoreError.NotFound) create(ref, value) else fail(reasonFor(prior.error))
        }
    }

    private suspend fun replace(ref: SecretRef, value: SecretValue, prior: SecretValue): SecretRequestEvent =
        writeVerified(ref, value, WriteMode.REPLACE) { provider.put(ref, prior, PutOptions(WriteMode.REPLACE)) }

    private suspend fun create(ref: SecretRef, value: SecretValue): SecretRequestEvent {
        val problem = itemAbsenceProblem(ref)
        if (problem != null) return fail(problem)
        return writeVerified(ref, value, WriteMode.CREATE) { provider.delete(ref.item) }
    }

    private suspend fun itemAbsenceProblem(ref: SecretRef): SecretFailureReason? {
        if (KeystoreCapability.LIST !in provider.describe().capabilities) return SecretFailureReason.TARGET_NOT_WRITABLE
        return when (val listing = guarded { provider.list(SecretScope(ref.provider, ref.path)) }) {
            is KeystoreResult.Failure -> reasonFor(listing.error)
            is KeystoreResult.Success -> {
                val present = ref.item in listing.value.entries || listing.value.truncated
                if (present) SecretFailureReason.TARGET_NOT_WRITABLE else null
            }
        }
    }

    private suspend fun writeVerified(
        ref: SecretRef,
        value: SecretValue,
        mode: WriteMode,
        undo: suspend () -> KeystoreResult<Unit>,
    ): SecretRequestEvent {
        val written = guarded { provider.put(ref, value, PutOptions(mode)) }
        if (written is KeystoreResult.Failure) return fail(reasonFor(written.error))
        if (readBackMatches(ref, value)) return SecretRequestEvent.Save
        val undone = guarded(undo)
        return fail(if (undone is KeystoreResult.Success) SecretFailureReason.VERIFY_FAILED else SecretFailureReason.ROLLBACK_FAILED)
    }

    private suspend fun readBackMatches(ref: SecretRef, value: SecretValue): Boolean {
        val readBack = guarded { provider.get(ref) }.valueOrNull() ?: return false
        return try {
            readBack.contentEqualsConstantTime(value)
        } finally {
            readBack.wipe()
        }
    }

    private suspend fun <T> guarded(call: suspend () -> KeystoreResult<T>): KeystoreResult<T> = try {
        call()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (expectedProviderFailure: Exception) {
        KeystoreResult.Failure(KeystoreError.Internal())
    }

    private fun refOf(target: SecretRequestTarget): SecretRef =
        SecretRef(KeystoreProviderId(target.keystore.value), SecretPath(target.item.value), SecretField(target.field.value))

    private fun fail(reason: SecretFailureReason): SecretRequestEvent = SecretRequestEvent.Fail(reason)

    private fun reasonFor(error: KeystoreError): SecretFailureReason = REASONS[error.code] ?: SecretFailureReason.VAULT_ERROR

    private companion object {
        val REASONS = mapOf(
            KeystoreErrorCode.LOCKED to SecretFailureReason.VAULT_LOCKED,
            KeystoreErrorCode.UNAVAILABLE to SecretFailureReason.VAULT_UNAVAILABLE,
            KeystoreErrorCode.DENIED to SecretFailureReason.VAULT_DENIED,
            KeystoreErrorCode.UNSUPPORTED to SecretFailureReason.VAULT_UNSUPPORTED,
            KeystoreErrorCode.CONFLICT to SecretFailureReason.TARGET_NOT_WRITABLE,
            KeystoreErrorCode.INVALID_VALUE to SecretFailureReason.VALUE_REJECTED,
        )
    }
}
