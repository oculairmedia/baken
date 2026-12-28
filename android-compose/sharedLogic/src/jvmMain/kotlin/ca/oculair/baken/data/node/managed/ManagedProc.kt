package ca.oculair.baken.data.node.managed

import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.UUID

internal object ManagedProc {
    private val proc = Path.of("/proc")

    fun bootId() = UUID.fromString(Files.readString(proc.resolve("sys/kernel/random/boot_id")).trim())

    data class ProcStat(val live: Boolean, val session: Long, val start: Long)

    private fun stat(process: Path): ProcStat? {
        val text = try {
            Files.readString(process.resolve("stat"), Charsets.ISO_8859_1)
        } catch (_: NoSuchFileException) {
            return null
        }
        val fields = text.substring(text.lastIndexOf(')') + 2).trim().split(' ')
        return ProcStat(fields[0] != "Z" && fields[0] != "X", fields[3].toLong(), fields[19].toLong())
    }

    fun scopeIsClear(scope: String): Boolean {
        if (!scope.startsWith('/') || scope == "/") return false
        if (".." in scope.split('/')) return false
        val family = currentFamily()
        return Files.newDirectoryStream(proc).use { entries ->
            entries.none { isScopeSurvivor(it, scope, family) }
        }
    }

    private fun currentFamily(): Set<Long> {
        val current = ProcessHandle.current()
        val ancestors = generateSequence(current) { it.parent().orElse(null) }.map { it.pid() }.toMutableSet()
        return current.descendants().use { it.toList() }.mapTo(ancestors) { it.pid() }
    }

    private fun isScopeSurvivor(entry: Path, scope: String, family: Set<Long>): Boolean {
        val pid = entry.fileName.toString().toLongOrNull() ?: return false
        if (pid in family || stat(entry)?.live != true) return false
        val group = cgroup(entry) ?: return stat(entry)?.live == true
        return group == scope || group.startsWith("$scope/")
    }

    internal fun cgroup(process: Path): String? = try {
        Files.readAllLines(process.resolve("cgroup")).singleOrNull { it.startsWith("0::") }?.removePrefix("0::")
    } catch (_: NoSuchFileException) {
        null
    }

    fun pidNamespace() = Files.readSymbolicLink(proc.resolve("self/ns/pid")).toString()

    fun stat(pid: Long): ProcStat? = stat(proc.resolve(pid.toString()))

    fun currentCgroup(): String? = cgroup(proc.resolve("self"))

    fun hasLiveSession(pid: Long, start: Long): Boolean = Files.newDirectoryStream(proc).use { entries ->
        entries.any { entry ->
            if (entry.fileName.toString().toLongOrNull() == null) return@any false
            val member = stat(entry)
            member != null && member.session == pid && member.start >= start && member.live
        }
    }
}
