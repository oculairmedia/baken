package com.letta.mobile.data.node.info

import kotlinx.coroutines.flow.MutableStateFlow

/** Where a node reads the runtime patch set its App Server applied. */
fun interface RuntimePatchSetSource {
    /** The set as last seen; [RuntimePatchSet.UNKNOWN] when there is none. */
    fun current(): RuntimePatchSet

    companion object {
        /** A node with no view of its App Server's boot output. */
        val Unknown: RuntimePatchSetSource = RuntimePatchSetSource { RuntimePatchSet.UNKNOWN }
    }
}

/**
 * Parses the patch loader's boot summary, `lcp-patches applied=N skipped=M ids_sha256=<hex>`. The
 * digest is optional: a loader that predates it prints the counts only.
 */
object RuntimePatchBootLine {
    private val SUMMARY = Regex("""\blcp-patches applied=(\d{1,6}) skipped=(\d{1,6})\b(?: ids_sha256=([0-9a-f]{64})\b)?""")

    /** The set [line] reports, or null when it is not the boot summary. */
    fun parse(line: String): RuntimePatchSet? =
        SUMMARY.find(line)?.let { match ->
            RuntimePatchSet(
                source = RuntimePatchSet.SOURCE_BOOT_LINE,
                applied = match.groupValues[1].toInt(),
                skipped = match.groupValues[2].toInt(),
                digest = match.groupValues[3].ifEmpty { null },
            )
        }
}

/**
 * Follows a supervised App Server's output lines and keeps the last boot summary it saw. A host that
 * reads its App Server's stderr feeds every line to [observe]; a restart's new summary replaces the old.
 */
class RuntimePatchBootLineObserver : RuntimePatchSetSource {
    private val last = MutableStateFlow(RuntimePatchSet.UNKNOWN)

    /** Records [line] when it is the patch loader's boot summary; ignores any other line. */
    fun observe(line: String) {
        RuntimePatchBootLine.parse(line)?.let { last.value = it }
    }

    override fun current(): RuntimePatchSet = last.value
}

/**
 * Reads the boot summary the patch loader writes to its status file (`LETTA_PATCH_STATUS_FILE`), for an
 * App Server this node does not supervise. [read] returns the file's text, or null when it is absent
 * or unreadable; it is read on every call, so an App Server restart's new summary is seen at once.
 */
class RuntimePatchStatusFileSource(private val read: () -> String?) : RuntimePatchSetSource {
    override fun current(): RuntimePatchSet =
        runCatching(read).getOrNull()
            ?.let(RuntimePatchBootLine::parse)
            ?.copy(source = RuntimePatchSet.SOURCE_STATUS_FILE)
            ?: RuntimePatchSet.UNKNOWN
}
