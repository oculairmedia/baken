package ca.oculair.baken.data.node.managed

import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.UUID

internal fun managedChildCommand(command: List<String>): List<String> = listOf(
    "/usr/bin/setsid", "/bin/sh", "-c",
    "IFS= read -r gate && [ \"\$gate\" = start ] && exec \"\$@\"", "managed-child",
) + command

internal data class ManagedChildIdentity(val pid: Long, val start: Long, val boot: UUID) {
    init {
        require(pid > 1 && start > 0)
    }

    fun encode() = "$pid\n$start\n$boot"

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
        fun capture(pid: Long) = ManagedChildIdentity(pid, checkNotNull(stat(proc.resolve(pid.toString()))).start, bootId())

        fun parse(value: String): ManagedChildIdentity {
            val fields = value.split('\n')
            require(fields.size == 3)
            return ManagedChildIdentity(fields[0].toLong(), fields[1].toLong(), UUID.fromString(fields[2]))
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
