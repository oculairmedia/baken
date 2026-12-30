package ca.oculair.baken.data.node.managed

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
        if (ManagedProc.bootId() == boot) {
            check(runCatching { ManagedProc.pidNamespace() == namespace }.getOrDefault(false)) { MANAGED_NAMESPACE_REQUIRED }
            val refusal = runCatching { ManagedProc.scopeRefusal(cgroup) }
                .getOrElse { throw IllegalStateException("$MANAGED_SCOPE_REQUIRED: scan failed: ${it.message}", it) }
            check(refusal == null) { "$MANAGED_SCOPE_REQUIRED: $refusal" }
        }
    }

    fun isGone(): Boolean {
        if (ManagedProc.bootId() != boot) return true
        val current = ManagedProc.stat(pid)
        return (current == null || current.start != start || !current.live) &&
            !ManagedProc.hasLiveSession(pid, start)
    }

    companion object {
        fun capture(pid: Long) = ManagedChildIdentity(
            pid, checkNotNull(ManagedProc.stat(pid)).start, ManagedProc.bootId(),
            runCatching { ManagedProc.currentCgroup() }.getOrNull().orEmpty(), ManagedProc.pidNamespace(),
        )

        fun parse(value: String): ManagedChildIdentity {
            val fields = value.split('\n')
            require(fields.size == 5)
            return ManagedChildIdentity(fields[0].toLong(), fields[1].toLong(), UUID.fromString(fields[2]), fields[3], fields[4])
        }
    }
}
