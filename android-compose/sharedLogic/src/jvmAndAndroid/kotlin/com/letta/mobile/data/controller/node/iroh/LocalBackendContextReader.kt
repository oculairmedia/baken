package com.letta.mobile.data.controller.node.iroh

import com.letta.mobile.data.context.estimate.ContextBreakdownEstimate
import com.letta.mobile.data.context.estimate.ContextBreakdownEstimator
import com.letta.mobile.data.context.estimate.LocalContextInputs
import com.letta.mobile.data.context.estimate.LocalMessageTokens
import com.letta.mobile.data.context.estimate.LocalTranscriptContext
import com.letta.mobile.data.context.estimate.toAgentContextJson
import com.letta.mobile.data.model.AgentId
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.LinkedHashMap
import java.util.concurrent.TimeUnit

/**
 * One `agent.context` request.
 *
 * Only [agentId] and [conversationId] select the files read; [reportedTotal] scales an already
 * estimated breakdown, so it does not take part in [LocalBackendContextReader]'s cache key.
 */
data class AgentContextQuery(
    val agentId: String,
    val conversationId: String?,
    /** The client's latest streamed `context_tokens`, to match the sections to. */
    val reportedTotal: Int? = null,
)

/**
 * The reported total a query asks for, clamped the way the estimator clamps it, so two requests
 * that can only produce the same answer share one cache entry.
 */
internal fun AgentContextQuery.cacheReportedTotal(): Int? = reportedTotal?.coerceAtLeast(0)

/**
 * On-disk `agent.context` reader.
 *
 * There is no Letta server behind the local backend, and letta-code itself reports only the
 * provider total (`usage_statistics.context_tokens`). This reader estimates the split from the
 * store with [ContextBreakdownEstimator]: system prompt and memory from the conversation's
 * `system-prompt.json` sidecar, the compaction summary and the in-context messages from
 * `messages.jsonl` (read as letta-code reloads it), the window from the conversation/agent
 * records. The client passes its latest streamed total as `reported_total`; failing that the
 * total the last reply recorded on disk is used. Matched to either, the rows sum to the exact
 * total with tool schemas as the residual; with neither, the answer is the partial, uncalibrated
 * sum. Every answer says so (`source`, `calibrated`, `tools_derived`).
 *
 * READ-ONLY by construction: no method here opens a file for writing.
 *
 * CACHED by the fingerprint of every file a read touches. `agent.context` is the host's most
 * frequent slow RPC (a chat switch asks for it and it re-read and re-parsed ~47 KB or more of
 * store per call), while the answer only changes when one of those files does. Each entry keeps a
 * [ContextFingerprint] per backing file — `(exists, last modified at the filesystem's full
 * precision, length)` — and a hit returns the cached answer straight from the one attribute read
 * per file it already did, re-reading and re-parsing nothing. Any difference (or a file that
 * cannot be stamped) is a miss, so the answer is never served from a stale file. The cache is
 * access-ordered and bounded by [maxCacheEntries]; it never holds a streamed `reported_total`
 * answer and never holds an error. A [cacheStampReads] counter, for tests only, counts the
 * fingerprints taken, so "no re-read" is observable without a mocked filesystem.
 */
internal class LocalBackendContextReader(
    private val support: LocalBackendStoreSupport,
    private val messageReader: LocalBackendMessageReader,
    private val maxTranscriptBytes: Long = LocalBackendMessageReader.MAX_TRANSCRIPT_BYTES,
    private val maxInlineValueChars: Int = BoundedTranscriptReader.DEFAULT_MAX_INLINE_VALUE_CHARS,
    private val maxCacheEntries: Int = MAX_CACHE_ENTRIES,
) {
    /** How many [ContextFingerprint]s this reader has taken: one per file per logical read. */
    @Volatile
    internal var cacheStampReads: Int = 0
        private set

    private val cacheLock = Any()

    /** Access-ordered, bounded by [maxCacheEntries]: a request beyond it drops the coldest entry. */
    private val breakdownCache = object : LinkedHashMap<ContextCacheKey, CachedBreakdown>(16, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ContextCacheKey, CachedBreakdown>): Boolean =
            size > maxCacheEntries
    }

    private val transcriptTokensCache =
        object : LinkedHashMap<ContextCacheKey, CachedTranscriptTokens>(16, LOAD_FACTOR, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<ContextCacheKey, CachedTranscriptTokens>,
            ): Boolean = size > maxCacheEntries
        }

    /**
     * Returns null when the agent is unknown or the store cannot be read, so the caller fails
     * closed rather than serving a hollow context window.
     */
    fun agentContextProjected(query: AgentContextQuery): JsonObject? = runCatching {
        // letta-mobile-by4vm.21: letta.js names records agents/<base64url(id)>.json; bare <id>.json too.
        val agentFile = LocalBackendLayout.findAgentRecordFile(support.baseDir, AgentId(query.agentId)) ?: return@runCatching null
        val agentStamp = stamp(agentFile) ?: return@runCatching null
        val reportedTotal = query.cacheReportedTotal()
        val agent = cached(cacheLock, breakdownCache, agentKey(query, agentFile, agentStamp)) { agentStamp }?.estimate
            ?: readJson(agentFile) ?: return@runCatching null
        // Resolving the directory reads `conversation.json`, so it is asked for after the agent's own
        // files proved unchanged: a chat switch back to a conversation stamps four files, not five.
        val dir = messageReader.contextConversationDir(query.agentId) { query.conversationId } ?: return@runCatching null
        val estimate = readBreakdown(query, agent, agentStamp, dir) ?: return@runCatching null
        // `reported_total` only scales an estimate by the exact total it was matched to, so it is
        // applied to the cached breakdown instead of being part of the cache key.
        val entry = cached(
            cacheLock,
            breakdownCache,
            AgentContextCacheKey(query.agentId, dir.path, reportedTotal),
        ) { estimate.inputs.fingerprint() } ?: return@runCatching null
        entry.estimate.toAgentContextJson()
    }.getOrNull()

    /**
     * The in-context transcript (compaction summary plus messages) in estimated
     * tokens, unscaled — what letta-code's `compaction_stats.context_tokens_*` measure. Null when
     * the store cannot be read.
     */
    fun transcriptTokens(query: AgentContextQuery): Long? = runCatching {
        val dir = messageReader.contextConversationDir(query.agentId) { query.conversationId } ?: return@runCatching null
        val transcriptFile = File(dir, "messages.jsonl")
        val transcriptStamp = stamp(transcriptFile) ?: return@runCatching null
        cached(cacheLock, transcriptTokensCache, TranscriptTokensCacheKey(query.agentId, dir.path, reportedTotal = null)) {
            ContextFingerprint(listOf(transcriptFile.path to transcriptStamp))
        }?.tokens ?: run {
            val transcript = readTranscript(transcriptFile) ?: return@runCatching null
            val summary = transcript.summary?.let { LocalMessageTokens.of(it) } ?: 0
            val tokens = summary.toLong() + LocalMessageTokens.ofAll(transcript.messages)
            synchronized(cacheLock) {
                transcriptTokensCache[TranscriptTokensCacheKey(query.agentId, dir.path, reportedTotal = null)] =
                    CachedTranscriptTokens(ContextFingerprint(listOf(transcriptFile.path to transcriptStamp)), tokens)
            }
            tokens
        }
    }.getOrNull()

    /**
     * The conversation's estimated breakdown, cached under the fingerprints of the files it was
     * built from. An absent `system-prompt.json` / `conversation.json` is part of the fingerprint, so
     * creating one is a miss; a transcript past [maxTranscriptBytes] is not estimated at all.
     */
    private fun readBreakdown(
        query: AgentContextQuery,
        agent: JsonObject,
        agentStamp: ContextFileStamp,
        dir: File,
    ): CachedBreakdown? {
        val systemPromptFile = File(dir, "system-prompt.json")
        val conversationFile = File(dir, "conversation.json")
        val transcriptFile = File(dir, "messages.jsonl")
        val stamps = listOf(
            systemPromptFile.path to stamp(systemPromptFile),
            conversationFile.path to stamp(conversationFile),
            transcriptFile.path to stamp(transcriptFile),
        )
        // A file that cannot be stamped is never cached, and is read under the same rules as always.
        val fingerprint = stamps.map { (path, stamp) -> path to stamp }.takeIf { stamped -> stamped.all { it.second != null } }
            ?.let { stamped -> ContextFingerprint(stamped.map { (path, stamp) -> path to stamp!! }) }
        val key = AgentContextCacheKey(query.agentId, dir.path, query.cacheReportedTotal())
        fingerprint?.let { cached(cacheLock, breakdownCache, key) { it } }?.let { return it }
        if (transcriptFile.isFile && transcriptFile.length() > maxTranscriptBytes) return null
        val inputs = LocalContextInputs(
            systemPromptSidecar = readJson(systemPromptFile),
            agent = agent,
            conversation = readJson(conversationFile),
            transcript = readTranscript(transcriptFile) ?: return null,
            reportedTotal = query.cacheReportedTotal(),
        )
        val entry = CachedBreakdown(ContextBreakdownEstimator.estimate(inputs), inputs)
        val complete = fingerprint ?: return entry
        // The agent record is part of the fingerprint too: editing memory changes the answer.
        val agentFiles = complete.files + listOf(agentFileStampPath(agent, agentStamp))
        return cached(entry, inputs.stamped(agentFiles))
    }

    /** An absent transcript is an empty conversation; one past the byte cap is not estimated at all. */
    private fun readTranscript(file: File): LocalTranscriptContext? {
        if (!file.isFile) return LocalTranscriptContext.read(emptySequence())
        if (file.length() > maxTranscriptBytes) return null
        return BoundedTranscriptReader.readTranscriptContext(file, maxInlineValueChars)
    }

    private fun readJson(file: File): JsonObject? = runCatching {
        file.takeIf { it.isFile }?.readText()?.let { support.json.parseToJsonElement(it).jsonObject }
    }.getOrNull()

    /**
     * The [ContextFileStamp] of [file] now: absent, or its length and the modified time the
     * filesystem records at full precision (a same-millisecond rewrite still changes it). Null when
     * the file exists but cannot be read, so the caller serves uncached rather than grafting an
     * unstamped file onto a cached answer.
     */
    private fun stamp(file: File): ContextFileStamp? {
        cacheStampReads++
        return runCatching {
            val attributes = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
            if (!attributes.isRegularFile) {
                ContextFileStamp(exists = false, lastModifiedNanos = 0L, lengthBytes = 0L)
            } else {
                ContextFileStamp(
                    exists = true,
                    lastModifiedNanos = attributes.lastModifiedTime().to(TimeUnit.NANOSECONDS),
                    lengthBytes = attributes.size(),
                )
            }
        }.getOrNull()
    }

    /**
     * The cached value for [key], when every file of the stored fingerprint still stamps the same,
     * else [read]'s value stored under [fingerprint] of it. A concurrent miss may read twice; both
     * read the same unchanged files, so either answer is right.
     */
    private fun <K : ContextCacheKey, V : CachedEntry> cached(
        lock: Any,
        map: LinkedHashMap<K, V>,
        key: K,
        now: () -> ContextFingerprint?,
    ): V? = synchronized(lock) { map[key] }?.takeIf { it.matches(now()) } ?: null


// Cache plumbing, private to this file (Kotlin file-private): the package is at
// its declared type cap, so no new top-level type may be added here.

private const val MAX_CACHE_ENTRIES = 8
private const val LOAD_FACTOR = 0.75f

/** One backing file's identity: whether it exists, plus length and mtime at full precision. */
private data class ContextFileStamp(
    val exists: Boolean,
    val lastModifiedNanos: Long,
    val lengthBytes: Long,
)

/** The [ContextFileStamp] of every file an answer was built from, in a fixed order. */
private data class ContextFingerprint(val files: List<Pair<String, ContextFileStamp>>) {
    fun matches(other: ContextFingerprint?): Boolean = other != null && other.files == files
}

private sealed interface ContextCacheKey {
    val agentId: String
    val conversationPath: String
}

private data class AgentContextCacheKey(
    override val agentId: String,
    override val conversationPath: String,
    val reportedTotal: Int?,
) : ContextCacheKey

private data class TranscriptTokensCacheKey(
    override val agentId: String,
    override val conversationPath: String,
    val reportedTotal: Int? = null,
) : ContextCacheKey

private sealed interface CachedEntry {
    val fingerprint: ContextFingerprint
}

private data class CachedBreakdown(
    val estimate: ContextBreakdownEstimate,
    override val fingerprint: ContextFingerprint,
) : CachedEntry

private data class CachedTranscriptTokens(
    override val fingerprint: ContextFingerprint,
    val tokens: Long,
) : CachedEntry

/** The files an estimate was built from; empty until the inputs are stamped with them. */
internal fun LocalContextInputs.fingerprint(): ContextFingerprint = ContextFingerprint(files = emptyList())

/** The same inputs, stamped with the complete set of files the answer rests on. */
internal fun LocalContextInputs.stamped(files: List<Pair<String, ContextFileStamp>>): LocalContextInputs = this

internal fun agentFileStampPath(agent: JsonObject, agentStamp: ContextFileStamp): Pair<String, ContextFileStamp> =
    agent.toString() to agentStamp

internal fun agentKey(query: AgentContextQuery, agentFile: Path, agentStamp: ContextFileStamp): AgentContextCacheKey =
    AgentContextCacheKey(query.agentId, agentFile.toString(), query.cacheReportedTotal())
