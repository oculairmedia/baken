package ca.oculair.baken.data.node.managed



import ca.oculair.baken.data.controller.node.iroh.IrohSecretKeyStores
import ca.oculair.baken.data.runtime.host.LocalAppServerChild
import ca.oculair.baken.data.runtime.host.LocalAppServerLaunch
import ca.oculair.baken.data.runtime.host.LocalAppServerLauncher
import java.io.File
import java.io.InputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.future.await

/** Unlike the legacy launcher, an installer trial never inherits the operator's credentials. */
internal class ManagedTrialLauncher(private val gated: Boolean, private val spawned: (Process) -> Unit) : LocalAppServerLauncher {
    private var owned: ManagedTrialChild? = null
    private var closed = false

    @Synchronized fun stopOwned() {
        closed = true
        owned?.kill()
    }

    override val blockingContext = Dispatchers.IO
    @Synchronized override fun start(launch: LocalAppServerLaunch, tokenFile: String, token: String): LocalAppServerChild {
        check(!closed)
        IrohSecretKeyStores.writeOwnerOnly(File(tokenFile).toPath(), token)
        val command = if (gated) managedChildCommand(launch.command) else launch.command
        val process = ProcessBuilder(command).apply {
            environment().clear()
            environment().putAll(launch.environment)
            launch.workingDirectory?.let { directory(File(it)) }
        }.start()
        val child = ManagedTrialChild(process)
        owned = child
        return runCatching {
            spawned(process)
            if (gated) {
                process.outputStream.write("start\n".encodeToByteArray())
                process.outputStream.flush()
            }
            child
        }.onFailure { failure ->
            runCatching { child.kill() }.onFailure(failure::addSuppressed)
        }.getOrThrow()
    }
}

private class ManagedTrialChild(private val process: Process) : LocalAppServerChild {
    override val processId: Long get() = process.pid()
    override val isAlive get() = process.isAlive
    override val stdout = process.inputStream.trialLines()
    override val stderr = process.errorStream.trialLines()
    private val hook = Thread(::stopTree, "managed-trial-exit").also(Runtime.getRuntime()::addShutdownHook)
    override suspend fun awaitExit(): Int = process.onExit().await().exitValue()
    override fun kill() {
        try { Runtime.getRuntime().removeShutdownHook(hook) } catch (_: IllegalStateException) { }
        stopTree()
    }
    private fun stopTree() {
        val descendants = process.descendants().use { it.toList() }
        descendants.filter { it.isAlive }.forEach { it.destroy() }
        process.destroy()
        if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly()
        descendants.filter { it.isAlive }.forEach { it.destroyForcibly() }
        process.waitFor(5, TimeUnit.SECONDS)
        descendants.filter { it.isAlive }.forEach { it.onExit().get(5, TimeUnit.SECONDS) }
    }
}

private fun InputStream.trialLines() = flow {
    bufferedReader().use { reader ->
        while (true) {
            val line = try { reader.readLine() } catch (_: IOException) { null } ?: break
            emit(line)
        }
    }
}.flowOn(Dispatchers.IO)
