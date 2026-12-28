package ca.oculair.baken.data.node.managed

import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.UUID

internal fun managedChildCommand(command: List<String>): List<String> = listOf(
    "/usr/bin/setsid", "/bin/sh", "-c",
    "IFS= read -r gate && [ \"\$gate\" = start ] && exec \"\$@\"", "managed-child",
) + command

internal const val MANAGED_SCOPE_REQUIRED = "Managed host recovery requires a dedicated cgroup v2 service or scope"

internal const val MANAGED_NAMESPACE_REQUIRED = "Managed host recovery requires the original PID namespace"

/** Moving outside the recorded cgroup requires privileges the child normally has only when running as root. */
internal data class ManagedChildIdentity(
    val pid: Long,
    val start: Long,
    val boot: UUID,
    val cgroup: String,
    val namespace: String,
) {
    init {
        require(pid > 1 && start > 0)
    }

    fun encode() = "$pid\n$start\n$boot\n$cgroup\n$namespace"

    fun verifyScope() {
        if (bootId() == boot) {
            check(runCatching { pidNamespace() == namespace }.getOrDefault(false)) { MANAGED_NAMESPACE_REQUIRED }
            val clear = runCatching { scopeIsClear(cgroup) }.getOrDefault(false)
            check(clear) { MANAGED_SCOPE_REQUIRED }
        }
    }

    fun isGone(): Boolean {
        if (bootId() != boot) return true
        val current = stat(proc.resolve(pid.toString()))
        if (current != null && current.start == start && current.live) return false
        return Files.newDirectoryStream(proc).use { entries ->
            entries.asSequence().filter { it.fileName.toString().toLongOrNull() != null }.none {
                val member = stat(it)
                member != null && member.session == pid && member.start >= start && member.live
            }
        }
    }

    companion object {
        fun capture(pid: Long) = ManagedChildIdentity(pid, checkNotNull(stat(proc.resolve(pid.toString()))).start, bootId(), runCatching { cgroup(proc.resolve("self")) }.getOrNull().orEmpty(), pidNamespace())

        fun parse(value: String): ManagedChildIdentity {
            val fields = value.split('\n')
            require(fields.size == 5)
            return ManagedChildIdentity(fields[0].toLong(), fields[1].toLong(), UUID.fromString(fields[2]), fields[3], fields[4])
        }
    }
}

private val proc = Path.of("/proc")

private fun bootId() = UUID.fromString(Files.readString(proc.resolve("sys/kernel/random/boot_id")).trim())

private data class ProcStat(val live: Boolean, val session: Long, val start: Long)

private fun stat(process: Path): ProcStat? {
    val text = try {
        Files.readString(process.resolve("stat"), Charsets.ISO_8859_1)
    } catch (_: NoSuchFileException) {
        return null
    }
    val fields = text.substring(text.lastIndexOf(')') + 2).trim().split(' ')
    return ProcStat(fields[0] != "Z" && fields[0] != "X", fields[3].toLong(), fields[19].toLong())
}

private fun scopeIsClear(scope: String): Boolean {
    if (!scope.startsWith('/') || scope == "/" || scope.split('/').any { it == ".." }) return false
    val current = ProcessHandle.current()
    val ancestors = generateSequence(current) { it.parent().orElse(null) }.map { it.pid() }.toSet()
    val family = current.descendants().use { it.toList() }.mapTo(ancestors.toMutableSet()) { it.pid() }
    return Files.newDirectoryStream(proc).use { entries ->
        entries.none { entry ->
            val pid = entry.fileName.toString().toLongOrNull()
            if (pid == null || pid in family || stat(entry)?.live != true) return@none false
            val group = cgroup(entry) ?: return@none stat(entry)?.live == true
            group == scope || group.startsWith("$scope/")
        }
    }
}

private fun cgroup(process: Path): String? = try {
    Files.readAllLines(process.resolve("cgroup")).singleOrNull { it.startsWith("0::") }?.removePrefix("0::")
} catch (_: NoSuchFileException) {
    null
}

private fun pidNamespace() = Files.readSymbolicLink(proc.resolve("self/ns/pid")).toString()
