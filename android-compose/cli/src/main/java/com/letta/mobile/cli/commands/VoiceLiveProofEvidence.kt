package com.letta.mobile.cli.commands

import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import com.letta.mobile.data.serialization.LettaJson
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** What the engine reports about itself: whether a call is in progress, and whether its upstream is ready. */
internal interface EngineProbe {
    /** True/false for `busy`; null when the adapter cannot be asked. */
    fun busy(): Boolean?

    /** Whether the engine's upstream says ready. */
    fun upstreamReady(): Boolean
}

/** The adapter's `/healthz`, read-only. */
internal class HttpEngineProbe(private val url: String = "http://127.0.0.1:8999/healthz") : EngineProbe {
    private fun read(): JsonObject? = runCatching {
        val connection = URI(url).toURL().openConnection().also { it.connectTimeout = TIMEOUT_MS; it.readTimeout = TIMEOUT_MS }
        connection.getInputStream().use { LettaJson.wire.parseToJsonElement(it.readBytes().decodeToString()).jsonObject }
    }.getOrNull()

    override fun busy(): Boolean? = read()?.get("busy")?.jsonPrimitive?.booleanOrNull

    override fun upstreamReady(): Boolean = (read()?.get("upstream") as? JsonObject)?.get("state")?.jsonPrimitive?.content == "ready"

    private companion object {
        const val TIMEOUT_MS = 3_000
    }
}

/** The engine's availability. The owner may be in a call: this only ever waits, it never pre-empts. */
internal class AdapterHealth(private val probe: EngineProbe = HttpEngineProbe(), private val now: () -> Long = System::nanoTime) {
    /** True/false for `busy`; null when the adapter cannot be asked. */
    fun busy(): Boolean? = probe.busy()

    /** Waits for the engine to be free and its upstream ready. Returns the milliseconds waited, or null when [limitMs] ran out first. */
    suspend fun awaitIdle(limitMs: Long, pollMs: Long = POLL_MS): Long? {
        val start = now()
        while ((now() - start) / NS_PER_MS < limitMs) {
            if (probe.busy() == false && probe.upstreamReady()) return (now() - start) / NS_PER_MS
            delay(pollMs)
        }
        return null
    }

    private companion object {
        const val POLL_MS = 1_000L
        const val NS_PER_MS = 1_000_000L
    }
}

/** Finds the evidence that an agent's identity reached the adapter for one call, in the two logs that record it. */
internal class ContextEvidenceReader(
    private val wrapperLog: File,
    private val journal: () -> String = ::adapterJournal,
) {
    /** The digest the host sends for an identity-only handoff: its name and first-sentence description, one per line. */
    fun expectedDigest(name: String, description: String): String =
        sha256(listOfNotNull(clean(name), clean(description.trim().split(SENTENCE_BREAK, limit = 2).first())).joinToString("\n"))

    /** Polls both logs for [callId] until both have it or [limitMs] passes. */
    suspend fun read(callId: String, expected: String?, limitMs: Long = LIMIT_MS): ContextEvidence {
        var found = ContextEvidence(expectedDigest = expected)
        var waited = 0L
        while (waited <= limitMs) {
            found = look(callId, expected)
            if (found.hostSentDigest != null && found.adapterAppliedDigest != null) break
            delay(POLL_MS)
            waited += POLL_MS
        }
        return found
    }

    private fun look(callId: String, expected: String?): ContextEvidence {
        val sent = wrapperLog.takeIf(File::isFile)?.useLines { lines -> lines.lastOrNull { "live.context.sent" in it && "callId=$callId" in it } }
        val applied = journal().lineSequence().lastOrNull { "live.context.applied" in it && "callId=$callId" in it }
        return ContextEvidence(
            hostSentDigest = sent?.field("digest"),
            hostSentNamed = sent?.field("named")?.toBooleanStrictOrNull(),
            adapterAppliedDigest = applied?.field("digest"),
            adapterAppliedNamed = applied?.field("named")?.lowercase()?.toBooleanStrictOrNull(),
            expectedDigest = expected,
        )
    }

    private fun String.field(name: String): String? = Regex("(?:^|\\s)$name=(\\S+)").find(this)?.groupValues?.get(1)

    private fun clean(text: String): String? = text.replace(Regex("[<>\\p{Cntrl}]"), " ").replace(Regex("\\s+"), " ").trim().ifEmpty { null }

    private fun sha256(text: String) = MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray()).joinToString("") { "%02x".format(it) }

    private companion object {
        const val LIMIT_MS = 6_000L
        const val POLL_MS = 500L
        val SENTENCE_BREAK = Regex("(?<=[.!?])\\s+|\\n")
    }
}

/** Why the evidence does not show the name arriving, or null when it does: both logs name the call with one digest. */
internal fun ContextEvidence.problem(): String? = when {
    hostSentDigest == null -> "context_not_sent_by_host"
    adapterAppliedDigest == null -> "context_not_applied_by_adapter"
    hostSentDigest != adapterAppliedDigest -> "context_digest_differs"
    hostSentNamed != true || adapterAppliedNamed != true -> "context_not_named"
    expectedDigest != null && hostSentDigest != expectedDigest -> "context_digest_not_expected"
    else -> null
}

/** The adapter's recent log, read through the journal (read-only). */
internal fun adapterJournal(): String {
    val process = ProcessBuilder("journalctl", "-u", "baken-voice-live", "--no-pager", "-o", "cat", "-n", "600")
        .redirectErrorStream(true).start()
    val text = process.inputStream.readBytes().decodeToString()
    process.waitFor(JOURNAL_TIMEOUT_S, TimeUnit.SECONDS)
    return text
}

private const val JOURNAL_TIMEOUT_S = 10L
