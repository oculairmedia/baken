package ca.oculair.baken.cli.commands.movecheck

import java.io.File
import java.security.MessageDigest
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Retain only protocol codes and finding categories. A peer's arbitrary strings stay out of CI. */
internal class MoveRefusal(frame: JsonObject) : Exception() {
    val reason = (frame["reason"] as? JsonPrimitive)?.contentOrNull?.takeIf { it in reasons }
        ?: (frame["error"] as? JsonPrimitive)?.contentOrNull?.takeIf { it in reasons }
        ?: "unknown_refusal"
    val findings = (frame["detail"] as? JsonArray).orEmpty().map { item ->
        val detail = (item as? JsonPrimitive)?.contentOrNull.orEmpty()
        val rule = detail.substringBefore(':').takeIf { it in rules }
        val field = detail.substringAfterLast(':').takeIf { it in fields }
        when {
            rule == "U" -> unclassified(detail.substringAfter(':'))
            rule != null -> listOfNotNull(rule, field).joinToString(":")
            detail.startsWith("profile/") -> "profile"
            else -> "path_or_other"
        }
    }.distinct().sorted()

    // Compare the anonymous segment fingerprints with static filenames in the pinned runtime.
    private fun unclassified(path: String): String {
        val hash = MessageDigest.getInstance("SHA-256")
        val kind = if (path.endsWith('/')) "directory" else "file"
        val segments = path.trimEnd('/').split('/', limit = MAX_SEGMENTS)
        return segments.joinToString("/", prefix = "U:$kind:") {
            hash.digest(it.encodeToByteArray()).toHexString().take(FINGERPRINT_LENGTH)
        }
    }

    private companion object {
        const val MAX_SEGMENTS = 6
        const val FINGERPRINT_LENGTH = 16
        val reasons = setOf(
            "move_aborted", "not_holder", "unknown_target", "core_off", "invalid_params", "refused",
            "prepare_timeout", "quiesce_timeout", "top_up_timeout", "verify_timeout", "checkpoint_failed",
            "checkpoint_timeout", "verify_failed", "peer_aborted", "fenced", "not_eligible", "bad_epoch",
            "store_format", "runtime_parity", "missing_profiles", "h1_violations", "path_conflicts", "no_replica",
        )
        val rules = setOf("I2", "I5", "U", "E6", "E8")
        val fields = setOf(
            "model", "cwd", "description", "memory_dir", "memoryDir", "MEMORY_DIR", "binding_value", "secret_pattern",
        )
    }
}

/** Report only known diagnostic categories, never a server message, identifier or file path. */
internal class MoveTurnFailure(stop: String, error: String?) : Exception() {
    val reason = stop.takeIf { it in stopReasons } ?: "turn_error"
    val categories = error.orEmpty().take(MAX_INPUT).lowercase().split(delimiters)
        .filter { it in known }.distinct().take(MAX_LABELS)

    private companion object {
        const val MAX_INPUT = 2048
        const val MAX_LABELS = 24
        val delimiters = Regex("[^a-z]+")
        val stopReasons = setOf("requires_approval", "error", "failed", "cancelled", "end_turn", "max_tokens")
        val known = setOf(
            "run", "runs", "id", "duplicate", "exists", "missing", "found", "conflict", "invalid", "not",
            "unknown", "failed", "unsupported", "unable", "cannot", "required", "initialize", "loading", "load",
            "read", "write", "provider", "profile", "binding", "bound", "handle", "model", "models", "lmstudio",
            "memory", "memfs", "git", "commit", "directory", "path", "file", "enoent", "eacces", "eexist",
            "agent", "conversation", "transcript", "message", "messages", "tool", "tools", "context", "window",
            "permission", "denied", "auth", "authentication", "api", "key", "credentials", "connection", "fetch",
            "timeout", "network", "socket", "refused", "econnrefused", "database", "sqlite", "constraint",
            "unique", "error", "unavailable", "undefined", "null", "state", "settings", "runtime", "session",
        )
    }
}

/** No command arguments, peer tokens, prompts or arbitrary server error text enter the CI log. */
internal class MoveReport(
    private val file: File,
    private val output: (String) -> Unit = ::println,
) {
    private val rows = mutableListOf<JsonObject>()
    private var traffic: JsonObject? = null

    fun recordTraffic(sentA: JsonObject, sentB: JsonObject) {
        traffic = buildJsonObject {
            put("a", sentA)
            put("b", sentB)
        }
    }

    var cleanupAttempted = false
        private set

    suspend fun step(name: String, action: suspend () -> JsonObject): Boolean {
        val started = TimeSource.Monotonic.markNow()
        if (name == "cleanup") cleanupAttempted = true
        var passed = false
        val evidence = try {
            withTimeout(180.seconds) { action() }.also { passed = true }
        } catch (timeout: TimeoutCancellationException) {
            failure(timeout)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failure(error)
        }
        val verdict = if (passed) "PASS" else "FAIL"
        val row = buildJsonObject {
            put("step", name)
            put("result", verdict)
            put("wall_ms", started.elapsedNow().inWholeMilliseconds)
            put("evidence", evidence)
        }
        rows += row
        save()
        output("MOVE_CHECK ${rows.size} $name $verdict $row")
        return passed
    }

    suspend fun cleanup(action: suspend () -> Unit) {
        cleanupAttempted = true
        val status = try {
            withTimeout(30.seconds) { action() }
            "deleted"
        } catch (_: TimeoutCancellationException) {
            "timed_out"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            "failed"
        }
        save(status)
    }

    private fun failure(error: Exception) = buildJsonObject {
        put("error", error.javaClass.simpleName)
        if (error is MoveTurnFailure) {
            put("reason", error.reason)
            put("categories", JsonArray(error.categories.map { JsonPrimitive(it) }))
        }
        if (error is MoveRefusal) {
            put("reason", error.reason)
            put("findings", JsonArray(error.findings.map { JsonPrimitive(it) }))
        }
        put("location", error.stackTrace.firstOrNull { "movecheck" in it.className }?.lineNumber)
    }

    private fun save(cleanup: String? = null) {
        val record = buildJsonObject {
            put("steps", JsonArray(rows))
            traffic?.let { put("bytes_sent", it) }
            cleanup?.let { put("cleanup_after_failure", it) }
        }
        file.writeText(record.toString())
    }
}
