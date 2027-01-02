package ca.oculair.baken.data.secrets.keystore

import ca.oculair.baken.data.secrets.AgentSecretChanges
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.secrets.AgentSecretKeys
import ca.oculair.baken.data.secrets.AgentSecretsException
import ca.oculair.baken.data.secrets.AgentSecretsSource
import ca.oculair.baken.data.secrets.SecretValue as VaultValue
import ca.oculair.baken.plugin.keystore.HealthStatus
import ca.oculair.baken.plugin.keystore.KeystoreCapability
import ca.oculair.baken.plugin.keystore.KeystoreDescriptor
import ca.oculair.baken.plugin.keystore.KeystoreError
import ca.oculair.baken.plugin.keystore.KeystoreHealth
import ca.oculair.baken.plugin.keystore.KeystoreProvider
import ca.oculair.baken.plugin.keystore.KeystoreProviderId
import ca.oculair.baken.plugin.keystore.KeystoreResult
import ca.oculair.baken.plugin.keystore.PutOptions
import ca.oculair.baken.plugin.keystore.RefProblem
import ca.oculair.baken.plugin.keystore.SecretField
import ca.oculair.baken.plugin.keystore.SecretListing
import ca.oculair.baken.plugin.keystore.SecretPath
import ca.oculair.baken.plugin.keystore.SecretRef
import ca.oculair.baken.plugin.keystore.SecretScope
import ca.oculair.baken.plugin.keystore.SecretValue
import ca.oculair.baken.plugin.keystore.WriteMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * The keystore provider the secret request feature writes through on a host that runs the agent
 * app: the App Server's own per-agent secret store, reached over [source] (`secret_list` and
 * `secret_apply`, see [ca.oculair.baken.data.secrets.AppServerAgentSecretsSource]).
 *
 * That store is where an agent's commands read `$NAME` from, so a value a person types for one of
 * their agents is usable by that agent at once and no third copy of it exists on the host. One
 * slot is one agent plus one name: the item `agents/<agentId>/<NAME>`, one field ([FIELD]).
 * Names are compared as the server stores them, so they are [AgentSecretKeys.normalize]d (trimmed,
 * upper case) first; a name that stays invalid after that is refused with
 * [KeystoreError.InvalidRef] and never repaired.
 *
 * - `get` lists the agent's keys and keeps only the one the ref names; the others never leave.
 * - `list` answers item names only; it never reads a value.
 * - `put` takes this agent's lock, lists, decides the write mode from that listing (a slot the
 *   listing showed is [KeystoreError.Conflict] under `CREATE`, a missing one
 *   [KeystoreError.NotFound] under `REPLACE`), and only then applies `secret_apply` with `set`.
 * - `delete` applies `secret_apply` with `unset` for the key the ref names.
 *
 * One lock per agent serializes every slot of that agent, so two writes of one agent can never both
 * believe the slot was missing. The caller owns and wipes the value it hands to `put`, and nothing
 * here prints a value, a key or an exception's message.
 */
internal class AgentStoreKeystoreProvider(private val source: AgentSecretsSource) : KeystoreProvider {
    /** One lock per agent id: every list-then-write pair of an agent happens under its own lock. */
    private val locks = ConcurrentHashMap<String, Mutex>()

    override fun describe(): KeystoreDescriptor = DESCRIPTOR

    /** Whether the store answers a list at all; a refused list is an unreachable store, not a locked one. */
    override suspend fun health(): KeystoreHealth = try {
        source.list(HEALTH_PROBE_AGENT)
        KeystoreHealth(HealthStatus.READY)
    } catch (expectedCancellation: CancellationException) {
        throw expectedCancellation
    } catch (expectedFailure: AgentSecretsException) {
        // A store that refuses a list is unreachable, not locked: `health` says so without a value.
        KeystoreHealth(HealthStatus.UNAVAILABLE)
    }

    override suspend fun get(ref: SecretRef): KeystoreResult<SecretValue> {
        val slot = Slot.of(ref) ?: return KeystoreResult.Failure(KeystoreError.InvalidRef(RefProblem.MALFORMED))
        return guarded {
            // The listing's other values are dropped, never copied out: only the named one leaves here.
            source.list(slot.agentId.value).firstOrNull { it.key == slot.key }
                ?.let { found -> KeystoreResult.Success(SecretValue.ofBytes(found.value.reveal().encodeToByteArray())) }
                ?: KeystoreResult.Failure(KeystoreError.NotFound(ref))
        }
    }

    override suspend fun list(scope: SecretScope): KeystoreResult<SecretListing> {
        if (scope.problemFor(PROVIDER) != null) return KeystoreResult.Failure(KeystoreError.InvalidRef(RefProblem.MALFORMED))
        val (agentId, key) = scope.target() ?: return KeystoreResult.Failure(KeystoreError.InvalidRef(RefProblem.MALFORMED))
        return guarded { KeystoreResult.Success(SecretListing(items(agentId, key), truncated = false)) }
    }

    override suspend fun put(ref: SecretRef, value: SecretValue, options: PutOptions): KeystoreResult<Unit> {
        val slot = Slot.of(ref) ?: return KeystoreResult.Failure(KeystoreError.InvalidRef(RefProblem.MALFORMED))
        value.valueProblem?.let { return KeystoreResult.Failure(KeystoreError.InvalidValue(it)) }
        return guarded {
            lockOf(slot.agentId).withLock { listThenWrite(slot, value, options.mode, ref) }
        }
    }

    override suspend fun delete(ref: SecretRef): KeystoreResult<Unit> {
        if (ref.field != null) return KeystoreResult.Failure(KeystoreError.InvalidRef(RefProblem.FIELD_NOT_ALLOWED))
        val slot = Slot.ofItem(ref) ?: return KeystoreResult.Failure(KeystoreError.InvalidRef(RefProblem.MALFORMED))
        return guarded { lockOf(slot.agentId).withLock { unset(slot) } }
    }

    /**
     * The write of [slot], decided by a list taken under the agent's lock: the store offers no
     * create-if-absent of its own, so the pair is what keeps two writes of one agent apart.
     */
    private suspend fun listThenWrite(
        slot: Slot,
        value: SecretValue,
        mode: WriteMode,
        ref: SecretRef,
    ): KeystoreResult<Unit> {
        val held = source.list(slot.agentId.value).any { it.key == slot.key }
        return when {
            mode == WriteMode.CREATE && held -> KeystoreResult.Failure(KeystoreError.Conflict(ref))
            mode == WriteMode.REPLACE && !held -> KeystoreResult.Failure(KeystoreError.NotFound(ref))
            else -> set(slot, value)
        }
    }

    /** Applies the one set of [slot]; the caller still owns [value] and reads it again to verify the write. */
    private suspend fun set(slot: Slot, value: SecretValue): KeystoreResult<Unit> = try {
        val text = value.revealSecretBytes { it.decodeToString() }
        source.apply(slot.agentId.value, AgentSecretChanges(set = mapOf(slot.key to VaultValue(text))))
        KeystoreResult.Done
    } catch (expectedFailure: AgentSecretsException) {
        // Diagnostics and exception text are dropped: only the fixed code leaves this provider.
        KeystoreResult.Failure(KeystoreError.Unavailable())
    }

    /** Applies the one unset of [slot]; a key the store does not hold answers `NotFound`. */
    private suspend fun unset(slot: Slot): KeystoreResult<Unit> {
        val held = source.list(slot.agentId.value).any { it.key == slot.key }
        if (!held) return KeystoreResult.Failure(KeystoreError.NotFound(slot.ref()))
        source.apply(slot.agentId.value, AgentSecretChanges(unset = setOf(slot.key)))
        return KeystoreResult.Done
    }

    /** The items [agentId]'s store holds, only [key]'s when one is named; no field and never a value. */
    private suspend fun items(agentId: AgentId, key: String?): List<SecretRef> =
        source.list(agentId.value).filter { key == null || it.key == key }
            .map { Slot(agentId, it.key).ref().item }.sortedBy { it.path.value }

    /** Every expected failure as a result with a fixed code; a provider never throws for one. */
    private suspend fun <T> guarded(block: suspend () -> KeystoreResult<T>): KeystoreResult<T> = try {
        block()
    } catch (expectedCancellation: CancellationException) {
        throw expectedCancellation
    } catch (expectedFailure: AgentSecretsException) {
        KeystoreResult.Failure(KeystoreError.Unavailable())
    } catch (expectedFailure: RuntimeException) {
        KeystoreResult.Failure(KeystoreError.Internal())
    }

    private fun lockOf(agentId: AgentId): Mutex = locks.computeIfAbsent(agentId.value) { Mutex() }

    /** One slot: the agent whose store holds it, and the key its name normalizes to. */
    private class Slot(val agentId: AgentId, val key: String) {
        /** The item and field naming this slot; null when the agent id or the key breaks its grammar. */
        fun ref(): SecretRef {
            val item = SecretRef(PROVIDER, SecretPath("$AGENTS/${agentId.value}/$key"))
            return if (item.path.isWellFormed) SecretRef(PROVIDER, item.path, SecretField(FIELD)) else item
        }

        companion object {
            /** The slot [ref] names, or null when it names no agent, no valid name, or no [FIELD]. */
            fun of(ref: SecretRef): Slot? {
                if (ref.problemFor(PROVIDER) != null || ref.field?.value != FIELD) return null
                return fromPath(ref.path.value)?.takeIf { AgentSecretKeys.isValid(it.key) }
            }

            /** The agent of an item `agents/<agentId>/<name>`; a delete names the item, not its field. */
            fun ofItem(ref: SecretRef): Slot? {
                if (ref.problemFor(PROVIDER) != null) return null
                return fromPath(ref.path.value)?.takeIf { AgentSecretKeys.isValid(it.key) }
            }

            private fun fromPath(path: String): Slot? {
                val segments = path.split('/')
                if (segments.size != 3 || segments[0] != AGENTS) return null
                return Slot(AgentId(segments[1]), AgentSecretKeys.normalize(segments[2]))
            }
        }
    }

    private companion object {
        val PROVIDER = KeystoreProviderId("appserver.agentstore")
        val DESCRIPTOR = KeystoreDescriptor(PROVIDER, KeystoreCapability.entries.toSet(), needsUnlock = false)
        const val AGENTS = "agents"
        const val FIELD = "value"

        /** The agent a health probe lists; the store answers any well-formed id. */
        const val HEALTH_PROBE_AGENT = "health-probe"
    }
}

/** What a listing scope names: `agents/<agentId>` or one item under it; null for anything else. */
private fun SecretScope.target(): Pair<AgentId, String?>? {
    val segments = prefix?.value?.split('/') ?: return null
    val agent = segments.getOrNull(1).orEmpty()
    val named = segments.first() == "agents" && agent.isNotEmpty()
    if (!named || segments.size > 3) return null
    return AgentId(agent) to segments.getOrNull(2)?.let(AgentSecretKeys::normalize)
}
