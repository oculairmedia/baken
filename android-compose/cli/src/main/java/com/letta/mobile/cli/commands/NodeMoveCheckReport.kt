package com.letta.mobile.cli.commands.movecheck

import java.io.File
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** No command arguments, peer tokens, prompts or arbitrary server error text enter the CI log. */
internal class MoveReport(
    private val file: File,
    private val output: (String) -> Unit = ::println,
) {
    private val rows = mutableListOf<JsonObject>()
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
        put("location", error.stackTrace.firstOrNull { "movecheck" in it.className }?.lineNumber)
    }

    private fun save(cleanup: String? = null) {
        val record = buildJsonObject {
            put("steps", JsonArray(rows))
            cleanup?.let { put("cleanup_after_failure", it) }
        }
        file.writeText(record.toString())
    }
}
