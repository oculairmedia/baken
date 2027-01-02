package ca.oculair.baken.data.secrets.keystore

import ca.oculair.baken.data.secrets.AgentSecretChanges
import ca.oculair.baken.data.secrets.AgentSecretKeys
import ca.oculair.baken.data.secrets.AgentSecretsException
import ca.oculair.baken.data.secrets.AgentSecretsSource
import ca.oculair.baken.data.secrets.SecretValue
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
import ca.oculair.baken.plugin.keystore.WriteMode
import ca.oculair.baken.plugin.keystore.SecretValue as KeystoreSecretValue
import kotlinx.coroutines.CancellationException
import java.util.concurrent.ConcurrentHashMap

/**
 * The keystore provider the secret request feature writes through on a host that runs the agent
 * app: the App Server's own per-agent secret store, reached over [source] (`secret_list` and
 * `secret_apply`, see [ca.oculair.baken.data.secrets.AppServerAgentSecretsSource]).
 *
 * That store is where an agent's commands read `$NAME` from, so a value a person types for one of
 * their agents is usable by that agent at once and no third copy of it exists on the host. One
 * slot is one agent plus one name: the item `agents/<agentId>/<name>`, one field ([FIELD]). Names
 * are compared as the server stores them, so they are [AgentSecretKeys.normalize]d (trimmed, upper
 * case) first, and a name that stays invalid after that is refused with [KeystoreError.InvalidRef]
 * rather than repaired.
 *
 * - `get` lists the agent's keys, keeps the one the ref names and wipes the others.
 * - `list` answers item names only; it never reads a value.
 * - `put` lists immediately before writing, under this agent's lock, and decides [WriteMode] from
 *   that listing: a slot the listing showed is refused with [KeystoreError.Conflict] under
 *   [WriteMode.CREATE], a missing one with [KeystoreError.NotFound] under [WriteMode.REPLACE]. Then
 *   `secret_apply` sets it. The value this provider is handed is wiped before it returns.
 * - `delete` unsets the slot: on the item, every key the agent's store holds.
 *
 * One lock per agent serializes the list-then-write pairs, so two writes of one agent cannot both
 * believe the slot was missing. Values never reach a log: the App Server's own frames are redacted
 * by `AgentSecretsRedaction`, and nothing here prints a value or an exception's message.
 */
class AgentStoreKeystoreProvider(private val source: AgentSecretsSource) : KeystoreProvider {
    /** Agents whose list-then-write pairs are serialized against each other. */
    private val locks = ConcurrentHashMap<String, Any>()

    override fun describe(): KeystoreDescriptor = DESCRIPTOR

    /** Whether the store answers a list at all; a refusal is an unreachable store, not a locked one. */
    override suspend fun health(): KeystoreHealth = try {
        source.list(PROBE_AGENT)
        KeystoreHealth(HealthStatus.READY)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (unreachable: AgentSecretsException) {
        KeystoreHealth(HealthStatus.UNAVAILABLE)
    }

    override suspend fun get(ref: SecretRef): KeystoreResult<KeystoreSecretValue> {
        val slot = Slot.of(ref) ?: return KeystoreResult.Failure(KeystoreError.InvalidRef(RefProblem.MALFORMED))
        return attempt {
            val listed = source.list(slot.agentId)
            listed.filterNot { it.key == slot.key }.forEach { it.value.wipe() }
            listed.firstOrNull { it.key == slot.key }
                ?.let { found -> KeystoreResult.Success(KeystoreSecretValue.ofBytes(found.value.reveal().encodeToByteArray())) }
                ?: KeystoreResult.Failure(KeystoreError.NotFound(ref))
        }
    }

    override suspend fun list(scope: SecretScope): KeystoreResult<SecretListing> {
        if (scope.problemFor(PROVIDER) != null) return KeystoreResult.Failure(KeystoreError.InvalidRef(RefProblem.MALFORMED))
        val agent = AgentOfScope.of(scope) ?: return KeystoreResult.Failure(KeystoreError.InvalidRef(RefProblem.MALFORMED))
        return attempt {
            val keys = source.list(agent).onEach { it.value.wipe() }.map { it.key }
            val entries = keys.mapNotNull { key -> Slot(agent, key).ref() }.filter(scope::contains).sortedBy { it.path.value }
            KeystoreResult.Success(SecretListing(entries, truncated = false))
        }
    }

    override suspend fun put(ref: SecretRef, value: KeystoreSecretValue, options: PutOptions): KeystoreResult<Unit> {
        val slot = Slot.of(ref) ?: return KeystoreResult.Failure(KeystoreError.InvalidRef(RefProblem.MALFORMED))
        value.valueProblem?.let { return KeystoreResult.Failure(KeystoreError.InvalidValue(it)) }
        return attempt {
            synchronized(locks.computeIfAbsent(slot.agentId) { Any() }) { listThenWrite(slot, value, options, ref) }
        }
    }

    override suspend fun delete(ref: SecretRef): KeystoreResult<Unit> {
        if (ref.problemFor(PROVIDER) != null) return KeystoreResult.Failure(KeystoreError.InvalidRef(RefProblem.MALFORMED))
        if (ref.field != null) return KeystoreResult.Failure(KeystoreError.InvalidRef(RefProblem.FIELD_NOT_ALLOWED))
        val agent = AgentOfItem.of(ref.path.value) ?: return KeystoreResult.Failure(KeystoreError.InvalidRef(RefProblem.MALFORMED))
        return attempt { unset(agent) }
    }

    /**
     * The write of [slot], decided by a list taken under the agent's lock: the store has no
     * create-if-absent of its own, so the pair is what keeps two writes of one agent apart.
     */
    private suspend fun listThenWrite(
        slot: Slot,
        value: KeystoreSecretValue,
        options: PutOptions,
        ref: SecretRef,
    ): KeystoreResult<Unit> {
        val held = source.list(slot.agentId).onEach { it.value.wipe() }.any { it.key == slot.key }
        return when {
            options.mode == WriteMode.CREATE && held -> KeystoreResult.Failure(KeystoreError.Conflict(ref))
            options.mode == WriteMode.REPLACE && !held -> KeystoreResult.Failure(KeystoreError.NotFound(ref))
            else -> set(slot, value)
        }
    }

    /** Applies the one set of [slot]; the value is wiped whatever happens. */
    private suspend fun set(slot: Slot, value: KeystoreSecretValue): KeystoreResult<Unit> = try {
        val text = value.revealSecretBytes { it.decodeToString() }
        source.apply(slot.agentId, AgentSecretChanges(set = mapOf(slot.key to SecretValue(text))))
        KeystoreResult.Done
    } catch (unreachable: AgentSecretsException) {
        KeystoreResult.Failure(KeystoreError.Unavailable())
    } finally {
        value.wipe()
    }

    /** Unships every key [agent]'s store holds, in one `secret_apply`. */
    private suspend fun unset(agent: String): KeystoreResult<Unit> {
        val keys = source.list(agent).onEach { it.value.wipe() }.map { it.key }
        if (keys.isEmpty()) return KeystoreResult.Failure(KeystoreError.NotFound(SecretRef(PROVIDER, SecretPath(agent))))
        source.apply(agent, AgentSecretChanges(unset = keys.toSet()))
        return KeystoreResult.Done
    }

    /** Every expected failure as a result with a fixed code; a provider never throws for one. */
    private suspend fun <T> attempt(block: suspend () -> KeystoreResult<T>): KeystoreResult<T> = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (unreachable: AgentSecretsException) {
        KeystoreResult.Failure(KeystoreError.Unavailable())
    } catch (unexpected: Exception) {
        KeystoreResult.Failure(KeystoreError.Internal())
    }

    /** One slot: the agent whose store holds it, and the key its name normalizes to. */
    private class Slot(val agentId: String, val key: String) {
        /** The item and field naming this slot; null when [agentId] or [key] breaks its grammar. */
        fun ref(): SecretRef? = SecretRef(PROVIDER, SecretPath(item())).takeIf { it.isWellFormed }
            ?.let { SecretRef(PROVIDER, it.path, SecretField(FIELD)) }

        private fun item(): String = "$AGENTS/$agentId/$key"

        companion object {
            /** The slot [ref] names, or null when it names no agent, no valid name, or no [FIELD]. */
            fun of(ref: SecretRef): Slot? {
                if (ref.problemFor(PROVIDER) != null || ref.field?.value != FIELD) return null
                val segments = ref.path.value.split('/')
                if (segments.size != 3 || segments[0] != AGENTS) return null
                val key = AgentSecretKeys.normalize(segments[2])
                return Slot(segments[1], key).takeIf { AgentSecretKeys.isValid(key) && it.ref() != null }
            }
        }
    }

    /** The agent a listing scope names: `agents/<agentId>`, or the whole store when it names none. */
    private object AgentOfScope {
        fun of(scope: SecretScope): String? {
            val segments = scope.prefix?.value?.split('/') ?: return EVERY_AGENT
            if (segments.first() != AGENTS) return null
            return segments.getOrNull(1)?.takeIf { segments.size == 2 && it.isNotEmpty() } ?: EVERY_AGENT
        }
    }

    /** The agent an item `agents/<agentId>/<name>` belongs to. */
    private object AgentOfItem {
        fun of(path: String): String? = path.split('/').takeIf { it.size == 3 && it[0] == AGENTS }?.get(1)
    }

    private companion object {
        val PROVIDER = KeystoreProviderId("appserver.agentstore")
        val DESCRIPTOR = KeystoreDescriptor(PROVIDER, KeystoreCapability.entries.toSet(), needsUnlock = false)
        const val AGENTS = "agents"
        const val FIELD = "value"

        /**
         * The agent a whole-store list asks about. The App Server answers per agent, so a listing
         * of every agent is not one call; the host only ever lists one agent's items.
         */
        const val EVERY_AGENT = ""
        const val PROBE_AGENT = "health-probe"
    }
}
