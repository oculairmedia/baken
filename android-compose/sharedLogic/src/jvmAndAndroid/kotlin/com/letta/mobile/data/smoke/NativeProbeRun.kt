package com.letta.mobile.data.smoke

import java.io.File
import java.security.MessageDigest

/**
 * Probes of native paths that a user action reaches but no screen does: the clipboard, an OS secret
 * vault, file dialogs, FFI bindings. A platform contributes one set per area it binds.
 */
interface NativeProbeSet {
    /** Probe name to probe: each returns what it read, and throws when its native path is broken. */
    fun probes(): Map<String, suspend () -> String>
}

/** One native path's outcome: [detail] is what it read, or why it failed. */
data class NativeProbeResult(val name: String, val passed: Boolean, val detail: String)

/**
 * Runs native probes once for an unattended launch and writes the report the native smoke reads (the
 * Android release probe logs the same lines). A
 * GraalVM native image only reaches these paths if its reachability metadata covers them, and a page
 * walk never touches them, so metadata tracing runs them too and the smoke fails when one does not
 * pass. [PROPERTY] names the report file.
 */
object NativeProbeRun {
    const val PROPERTY: String = "letta.desktop.probeFile"

    /** The report file the launch asked for, or null when this is not a probing launch. */
    fun requestedReport(): File? = System.getProperty(PROPERTY)?.takeIf(String::isNotBlank)?.let(::File)

    /** Runs every probe of every set in order, then [extra]; a probe that throws fails alone. */
    suspend fun runAll(sets: List<NativeProbeSet>, extra: Map<String, suspend () -> String>): List<NativeProbeResult> =
        runAll(sets, extra) {}

    /** Emits each start and result as it happens and emits done after the last probe. */
    suspend fun runAll(
        sets: List<NativeProbeSet>,
        extra: Map<String, suspend () -> String>,
        emit: (String) -> Unit,
    ): List<NativeProbeResult> {
        val results = (sets.flatMap { it.probes().entries } + extra.entries).map { (name, block) ->
            emit("start $name")
            probe(name, block).also { emit(it.reportLine()) }
        }
        emit("done")
        return results
    }

    /** Runs one probe: what it read, or the error with its root cause, where a missing registration usually names itself. */
    suspend fun probe(name: String, block: suspend () -> String): NativeProbeResult =
        runCatching { block() }.fold(
            { NativeProbeResult(name, passed = true, detail = it) },
            { NativeProbeResult(name, passed = false, detail = failure(it)) },
        )

    /** `pass|fail <name> <detail>` per probe, then `done`, so a reader knows the run finished. */
    fun reportLines(results: List<NativeProbeResult>): List<String> =
        results.map { it.reportLine() } + "done"

    private fun NativeProbeResult.reportLine(): String =
        "${if (passed) "pass" else "fail"} $name ${detail.lineSequence().first()}"

    /** Writes [reportLines] to [file], the report the desktop native smoke reads. */
    fun report(file: File, results: List<NativeProbeResult>) {
        file.parentFile?.mkdirs()
        file.writeText(reportLines(results).joinToString("\n", postfix = "\n"))
    }

    /**
     * What a report says about text it did not write, such as a user's clipboard: a digest, never the
     * text, since a clipboard holds passwords and sign-in links. `none` when there was no text.
     */
    fun digest(text: String?): String = text?.let {
        "sha256:" + MessageDigest.getInstance("SHA-256").digest(it.encodeToByteArray()).joinToString("") { b -> "%02x".format(b) }
    } ?: "none"

    private fun failure(error: Throwable): String {
        val root = generateSequence(error) { it.cause }.last()
        val head = "${error::class.qualifiedName}: ${error.message}"
        return if (root === error) head else "$head; root ${root::class.qualifiedName}: ${root.message}"
    }
}
