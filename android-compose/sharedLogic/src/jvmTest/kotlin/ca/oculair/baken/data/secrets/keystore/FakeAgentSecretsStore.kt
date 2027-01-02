package ca.oculair.baken.data.secrets.keystore

import ca.oculair.baken.data.secrets.AgentSecret
import ca.oculair.baken.data.secrets.AgentSecretChanges
import ca.oculair.baken.data.secrets.AgentSecretsException
import ca.oculair.baken.data.secrets.AgentSecretsSource
import ca.oculair.baken.data.secrets.SecretValue
import java.util.concurrent.atomic.AtomicInteger

/**
 * A fake App Server agent-secret store: one map per agent id, exactly what `secret_list` and
 * `secret_apply` answer for. Every call it serves is recorded, so a test can prove what reached the
 * server, and [writes] counts the `secret_apply` batches that actually changed something.
 */
internal class FakeAgentSecretsStore : AgentSecretsSource {
    private val stores = linkedMapOf<String, LinkedHashMap<String, String>>()

    /** Every call, as `<verb> <agentId>` plus the names it touched; never a value. */
    val calls = java.util.Collections.synchronizedList(mutableListOf<String>())

    /** How many `secret_apply` batches were served. */
    val writes = AtomicInteger(0)

    /** When set, every call fails with it. */
    var failWith: AgentSecretsException? = null

    override suspend fun list(agentId: String): List<AgentSecret> {
        served("secret_list $agentId")
        return store(agentId).map { (key, value) -> AgentSecret(key, SecretValue(value)) }.sortedBy { it.key }
    }

    override suspend fun apply(agentId: String, changes: AgentSecretChanges): List<String> {
        val names = changes.set.keys + changes.unset
        served("secret_apply $agentId ${names.sorted().joinToString(",")}")
        writes.incrementAndGet()
        val store = store(agentId)
        changes.unset.forEach(store::remove)
        changes.set.forEach { (key, value) -> store[key] = value.reveal() }
        return store.keys.sorted()
    }

    /** Stores [text] under [key] for [agentId], as if a person had saved it earlier. */
    fun seed(agentId: String, key: String, text: String) {
        store(agentId)[key] = text
    }

    /** The text [agentId]'s store holds under [key], or null. */
    fun stored(agentId: String, key: String): String? = stores[agentId]?.get(key)

    /** Every key [agentId]'s store holds. */
    fun keys(agentId: String): Set<String> = stores[agentId]?.keys.orEmpty().toSet()

    /** Every value the store holds, for a scan of a sink that must hold none of them. */
    fun allValues(): List<String> = stores.values.flatMap { it.values }

    private fun store(agentId: String): LinkedHashMap<String, String> {
        failWith?.let { throw it }
        return stores.getOrPut(agentId) { linkedMapOf() }
    }

    private fun served(call: String) {
        failWith?.let { throw it }
        calls += call
    }
}
