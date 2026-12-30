package ca.oculair.baken.data.node.core

import ca.oculair.baken.core.ffi.AgentRuntimeSpec
import ca.oculair.baken.core.ffi.HostException
import ca.oculair.baken.core.ffi.QuiesceOutcome
import ca.oculair.baken.core.ffi.RuntimeHost
import ca.oculair.baken.core.ffi.RuntimeInfo
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.cron.CronPlacementFence
import ca.oculair.baken.data.runtime.host.LocalAppServerHost
import ca.oculair.baken.data.runtime.host.LocalAppServerLease
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Turn-level control of the running letta-code App Server, which the core asks for around moves
 * and checkpoints. The App Server host itself only starts and stops the process;
 * [TrackedRuntimeTurnControl] answers from the turns the App Server clients run.
 */
interface RuntimeTurnControl {
    /** Waits up to [timeout] for [agent]'s turn to finish; true when idle. */
    suspend fun quiesce(agent: AgentId, timeout: Duration): Boolean

    /**
     * Confirms [agent] has nothing left for letta-code to write before the core checkpoints it, and
     * throws an [IllegalStateException] when it cannot (runtime-host-v1 RH-7a).
     */
    suspend fun checkpoint(agent: AgentId)

    /** Aborts [agent]'s in-flight turn. */
    suspend fun abortTurn(agent: AgentId)

    /** No turn tracking: always idle, checkpoints and aborts do nothing. */
    object Untracked : RuntimeTurnControl {
        override suspend fun quiesce(agent: AgentId, timeout: Duration): Boolean = true

        override suspend fun checkpoint(agent: AgentId) = Unit

        override suspend fun abortTurn(agent: AgentId) = Unit
    }
}

/**
 * The core's [RuntimeHost] over the shared [LocalAppServerHost]: starting an agent's runtime
 * acquires an App Server lease for it (one App Server serves every agent the node holds), stopping
 * it closes the lease, and turn-level calls go to [turns]. [runtimeInfo] answers node.info's
 * runtime fields from what the platform already knows.
 *
 * One App Server process serves every agent, so a spec's environment cannot be applied per agent:
 * the platform launches that process with it. [start] refuses a spec whose `LETTA_LOCAL_BACKEND_DIR`
 * is not the directory the App Server runs on ([launchBackendDir]), since the core would then export
 * a tree the runtime does not write (runtime-host-v1 RH-1).
 */
internal class LocalAppServerRuntimeHost(
    private val appServer: LocalAppServerHost,
    private val runtimeInfo: () -> RuntimeInfo,
    private val launchBackendDir: () -> File,
    private val turns: RuntimeTurnControl = RuntimeTurnControl.Untracked,
    private val cron: CronPlacementFence? = null,
) : RuntimeHost {
    internal var deferred = false
    private val leases = ConcurrentHashMap<String, LocalAppServerLease>()

    override fun info(): RuntimeInfo = runtimeInfo()

    override suspend fun start(spec: AgentRuntimeSpec): String = hostCall {
        if (appServer.runningLaunch?.backendDir == null) requireLaunchBackend(spec, launchBackendDir())
        // The actor awaits start before publishing the active gate. Joined activation must not
        // spawn here. No server endpoint exists until the placement subscriber launches a child.
        if (deferred) return@hostCall ""
        val lease = appServer.acquireChecked { actual -> requireLaunchBackend(spec, File(actual)) }
        leases.put(spec.agentId, lease)?.close()
        lease.serverUrl
    }

    override suspend fun stop(agent: String) {
        cron?.reopen(AgentId(agent))
        leases.remove(agent)?.close()
    }

    /**
     * RH-5 and RH-3b.4: closes the cron fence for [agent] first, so the scheduler queues and starts no occurrence
     * from here on, then waits for the occurrences already in flight to settle and for the agent's turns.
     */
    override suspend fun quiesce(agent: String, timeoutMs: ULong): QuiesceOutcome = hostCall {
        val id = AgentId(agent)
        val timeout = timeoutMs.toLong().coerceAtLeast(0).milliseconds
        val started = TimeSource.Monotonic.markNow()
        cron?.close(id)
        val settled = cron == null || cron.inFlight(id).isEmpty() || withTimeoutOrNull(timeout) {
            while (cron.inFlight(id).isNotEmpty()) delay(CRON_POLL)
            true
        } == true
        val idle = settled && turns.quiesce(id, (timeout - started.elapsedNow()).coerceAtLeast(Duration.ZERO))
        if (idle) QuiesceOutcome.IDLE else QuiesceOutcome.BUSY
    }

    override suspend fun checkpoint(agent: String) = hostCall { turns.checkpoint(AgentId(agent)) }

    override suspend fun abortTurn(agent: String) = hostCall { turns.abortTurn(AgentId(agent)) }

    override fun endpoint(): String? = leases.values.firstOrNull()?.serverUrl

    private fun requireLaunchBackend(spec: AgentRuntimeSpec, launch: File) {
        val wanted = spec.env[BACKEND_DIR_ENV] ?: spec.backendDir
        check(File(wanted).absoluteFile.normalize() == launch.absoluteFile.normalize()) {
            "$BACKEND_DIR_MISMATCH: $wanted is not ${launch.path}"
        }
    }

    /** Runs [block], reporting a platform failure to the core as [HostException.Failed]. */
    private suspend fun <T> hostCall(block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("SwallowedException") e: IllegalStateException) {
        throw HostException.Failed(e.message ?: e.toString())
    }
}

private const val BACKEND_DIR_ENV = "LETTA_LOCAL_BACKEND_DIR"
private val CRON_POLL = 50.milliseconds
private const val BACKEND_DIR_MISMATCH = "backend_dir_mismatch"
