package ca.oculair.baken.data.node.scratch.live

import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.data.controller.node.iroh.FileIrohSecretKeyStore
import ca.oculair.baken.data.controller.node.iroh.IrohSecretKeyStores
import ca.oculair.baken.data.node.managed.ManagedPairMember
import ca.oculair.baken.data.node.managed.ManagedRootMode
import ca.oculair.baken.data.node.managed.ManagedRootSpec
import ca.oculair.baken.data.node.core.forCoreEndpoint
import ca.oculair.baken.data.node.core.parsePeerAddress
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

internal suspend fun withScratchPair(run: suspend (ScratchPair) -> Unit) = ScratchPair().use { it.start(run) }

internal class ScratchPair(private val phone: ScratchPhoneNetwork? = null) : AutoCloseable {
    private val output = File(System.getProperty("scratch.output") ?: project.resolve("android-compose/build").path)
    val trial = Files.createTempDirectory(output.toPath(), "scratch-").toFile()
    val host = Member(trial.resolve("host"), phone)
    val desktop = Member(trial.resolve("desktop"), phone)

    val invitation = ScratchEnrollment(trial, host, desktop)

    suspend fun start(run: suspend (ScratchPair) -> Unit) = invitation.pair {
        invitation.requireRoute()
        host.start(invitation)
        desktop.start(invitation)
        connect()
        run(this)
    }

    suspend fun restart() {
        desktop.stopForRestart()
        host.stopForRestart()
        invitation.requireRoute()
        host.requireRefusal(invitation, WorkerFault.OLD_VERSION)
        host.requireRefusal(invitation, WorkerFault.OPT_OUT)
        host.requireRefusal(invitation, WorkerFault.NO_CORE)
        host.reopen(invitation)
        invitation.requireRoute()
        desktop.reopen(invitation)
        connect()
    }

    private suspend fun connect() {
        val patches = host.dir.resolve("lcp-patches.status").readText()
        check("skipped=0 " in patches && patches == desktop.dir.resolve("lcp-patches.status").readText())
        invitation.requireRoute()
        host.command("connect ${desktop.dir.resolve("core.peer").readText()}")
        host.command("online ${desktop.id}")
        desktop.command("online ${host.id}")
    }

    override fun close() {
        invitation.stop()
        try { desktop.close() } finally { host.close() }
    }
}

private val project get() = File(checkNotNull(System.getProperty("scratch.root")))
private val library get() = project.resolve("core/target/debug/libbaken_core.so")
private val patches get() = project.resolve("scripts/appserver/runtime-patches")

internal enum class WorkerFault { OLD_VERSION, OPT_OUT, NO_CORE, CHILD_EXITS, NONE }

internal class Member(val dir: File, val phone: ScratchPhoneNetwork? = null) : AutoCloseable {
    val clientKey = IrohSecretKeyStores.generateKeyBytes()
    val managed get() = dir.resolve("managed")
    fun spec(mode: ManagedRootMode) = ManagedRootSpec(managed, dir.parentFile.resolve("membership"), id, mode,
        if (dir.name == "host") ManagedPairMember.HOST else ManagedPairMember.DESKTOP)
    val id get() = dir.resolve("identity").readText()
    val backend get() = File(dir.resolve("backend.path").readText())
    val workerPid get() = checkNotNull(server).pid()
    val log = dir.resolve("prompts")
    private var server: Process? = null
    private var admissionConnection: AutoCloseable? = null
    private var model: Process? = null
    private var closed = false
    private var receipts = ArrayBlockingQueue<String>(2)
    // The live worker holds one reader until shutdown; a concurrent refusal probe needs its own.
    private val reader = Executors.newFixedThreadPool(2)
    private val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
    private val url = "http://127.0.0.1:$port/v1"

    val shell get() = dir.resolve("shell.key").readBytes()
    suspend fun coreKey() = FileIrohSecretKeyStore(dir.resolve("shell.key").path).forCoreEndpoint(true).loadOrCreate()

    suspend fun prepare(): ByteArray {
        System.setProperty("uniffi.component.baken_core.libraryOverride", library.path)
        check(dir.mkdirs())
        val secret = coreKey()
        dir.resolve("identity").writeText(nodeIdOfSecretKey(secret))
        dir.resolve("client.id").writeText(nodeIdOfSecretKey(clientKey))
        patches.resolve("mods/profile-provider.mjs").copyTo(dir.resolve("config/mods/profile-provider.mjs"))
        dir.resolve("profiles.json").writeText("""{"check":{"name":"Scratch","contextWindow":32768,"maxTokens":1024}}""")
        dir.resolve("bindings.json").writeText("""{"check":{"handle":"lmstudio/ci/move-check"}}""")
        dir.resolve("model.url").writeText(url)
        dir.resolve("auth.json").writeText(
            """{"version":1,"providers":{"lc-lmstudio":{"id":"local-provider-lc-lmstudio","name":"lc-lmstudio",
                "provider_type":"lmstudio","provider_category":"byok","auth":{"type":"api","key":"lm-studio"},"base_url":"$url"}}}""",
        )
        return secret
    }

    suspend fun start(invitation: ScratchEnrollment) {
        val fake = process(System.getProperty("scratch.node"), project.resolve("scripts/embedded-runtime/fake-llm.cjs").path)
        fake.environment().putAll(mapOf(
            "FAKE_LLM_MOVE_CHECK" to "1", "FAKE_LLM_PORT" to port.toString(), "FAKE_LLM_LOG" to log.path,
            "FAKE_LLM_MODEL" to "ci/move-check",
        ))
        val child = startOwned(fake.redirectErrorStream(true), runtime = false)
        val banner = reader.submit<String> { child.inputReader().readLine() }.get(10, TimeUnit.SECONDS)
        check(banner == "fake llm on 127.0.0.1:$port")
        startWorker(invitation, ManagedRootMode.PROVISION)
    }

    fun stopForRestart() {
        withdraw()
        check(stopped() && server?.exitValue() == 0) { "${dir.name}: managed worker did not stop cleanly" }
        stopAdmissionConnection()
    }

    suspend fun reopen(invitation: ScratchEnrollment) = startWorker(invitation, ManagedRootMode.REOPEN)

    fun requireUnauthenticatedRefusal() {
        val attempt = worker(ManagedRootMode.PROVISION).redirectError(dir.resolve("unauthenticated.log")).start()
        try {
            attempt.outputStream.close()
            check(attempt.waitFor(35, TimeUnit.SECONDS) && attempt.exitValue() != 0)
            check("SCRATCH ready" !in attempt.inputReader().readText())
        } finally {
            if (attempt.isAlive) attempt.destroyForcibly().waitFor(10, TimeUnit.SECONDS)
        }
    }

    suspend fun requireRefusal(invitation: ScratchEnrollment, fault: WorkerFault) {
        val log = dir.resolve("refusal-${fault.name.lowercase()}.log")
        val attempt = worker(ManagedRootMode.REOPEN, fault).redirectError(log).start()
        try {
            val input = attempt.inputReader()
            val pairing = receipt(input)
            if (fault == WorkerFault.NONE || fault == WorkerFault.CHILD_EXITS) {
                connectAdmission(invitation, attempt, pairing).use {
                    check(receipt(input) == null) { "Refusal came after starting; see $log" }
                }
            } else {
                check(pairing == null) { "Unexpected startup for $fault; see $log" }
            }
            check(attempt.waitFor(35, TimeUnit.SECONDS) && attempt.exitValue() != 0) { "Unexpected ready worker; see $log" }
        } finally {
            if (attempt.isAlive) {
                attempt.outputStream.close()
                if (!attempt.waitFor(10, TimeUnit.SECONDS)) attempt.destroyForcibly()
            }
        }
    }

    private suspend fun startWorker(invitation: ScratchEnrollment, mode: ManagedRootMode) {
        check(server?.isAlive != true)
        val receipts = ArrayBlockingQueue<String>(2)
        this.receipts = receipts
        val process = startOwned(worker(mode).redirectError(dir.resolve("worker.log")), runtime = true)
        // Drain stdout between commands too: a pipe full of diagnostics blocks the worker's turn delivery.
        reader.execute {
            try {
                process.inputReader().useLines { lines ->
                    lines.filter { it.startsWith("SCRATCH ") }.forEach { receipts.put(it) }
                }
            } finally {
                receipts.offer("EOF")
            }
        }
        admissionConnection = connectAdmission(invitation, process, receipts.poll(75, TimeUnit.SECONDS))
        expect("ready")
        check(parsePeerAddress(dir.resolve("core.peer").readText()).nodeId == id)
    }

    private suspend fun connectAdmission(invitation: ScratchEnrollment, process: Process, event: String?): AutoCloseable {
        check(event?.startsWith("SCRATCH pairing ") == true) { "${dir.name}: no pairing endpoint; see worker log" }
        process.outputWriter().apply { write("${invitation.workerProof()}\n"); flush() }
        return invitation.connectWorker(event.substringAfter("SCRATCH pairing "))
    }

    private fun worker(mode: ManagedRootMode, fault: WorkerFault = WorkerFault.NONE): ProcessBuilder {
        val resources = if (fault == WorkerFault.NO_CORE) dir.resolve("no-core").path else library.parent
        val version = if (fault == WorkerFault.OLD_VERSION) "runtime-host-v2" else "runtime-host-v3"
        val arguments = buildList {
            add(File(System.getProperty("java.home"), "bin/java").path)
            add("-Duser.home=$dir")
            if (fault == WorkerFault.OPT_OUT) add("-Dbaken.coreNode=off")
            add("-Dcompose.application.resources.dir=$resources")
            addAll(listOf("-cp", System.getProperty("scratch.classpath"), ScratchWorker::class.java.name, dir.path, mode.name, version))
        }
        return process(*arguments.toTypedArray()).apply {
            environment().putAll(runtimeEnvironment())
            phone?.let {
                environment()["SCRATCH_PHONE_BIND"] = it.bind
                it.publicId?.let { id -> environment()["SCRATCH_PHONE_PUBLIC_ID"] = id }
                if (it.signedInvites) environment()["SCRATCH_PHONE_SIGNED_INVITES"] = "1"
            }
            if (fault == WorkerFault.CHILD_EXITS) environment()["LETTA_CLI_PATH_REAL"] = "/bin/false"
        }
    }

    @Synchronized
    private fun startOwned(builder: ProcessBuilder, runtime: Boolean): Process {
        check(!closed)
        return builder.start().also { if (runtime) server = it else model = it }
    }

    private fun process(vararg args: String) = ProcessBuilder(*args).directory(dir).apply {
        environment().clear()
        environment()["PATH"] = File(System.getProperty("scratch.node")).parent + ":/usr/bin:/bin"
        environment()["HOME"] = dir.path
        System.getProperty("scratch.libraryPath")?.let { environment()["LD_LIBRARY_PATH"] = it }
    }

    private fun runtimeEnvironment() = mapOf(
        "LETTA_CLI_PATH_REAL" to project.resolve("android-compose/build/pinned/runtime/node_modules/@letta-ai/letta-code/letta.js").path,
        "NODE_OPTIONS" to "--import=${patches.resolve("letta-code-patch-register.mjs").toURI()}",
        "LETTA_PATCH_STATUS_FILE" to dir.resolve("lcp-patches.status").path,
        "LETTA_CONFIG_DIR" to dir.resolve("config").path,
        "LETTA_LOCAL_BACKEND_EXPERIMENTAL" to "1", "LETTA_LOCAL_BACKEND_EXECUTOR" to "pi",
        "LETTA_MODEL_PROFILES" to dir.resolve("profiles.json").path,
        "LETTA_MODEL_PROFILE_BINDINGS" to dir.resolve("bindings.json").path,
        "GIT_AUTHOR_NAME" to "Trial", "GIT_COMMITTER_NAME" to "Trial",
        "GIT_AUTHOR_EMAIL" to "trial@example.invalid", "GIT_COMMITTER_EMAIL" to "trial@example.invalid",
    )

    private fun expect(event: String) {
        val receipt = receipts.poll(75, TimeUnit.SECONDS)
        check(receipt == "SCRATCH $event") { "${dir.name}: no $event; see ${dir.resolve("worker.log")}" }
    }

    private fun receipt(input: java.io.BufferedReader): String? = reader.submit<String?> {
        generateSequence(input::readLine).firstOrNull { it.startsWith("SCRATCH ") }
    }.get(75, TimeUnit.SECONDS)

    fun stopAdmissionConnection() {
        admissionConnection?.close()
        admissionConnection = null
    }

    suspend fun command(line: String) = runInterruptible(Dispatchers.IO) {
        checkNotNull(server).outputWriter().apply { write("$line\n"); flush() }
        expect("done")
    }

    fun withdraw() {
        server?.takeIf { it.isAlive }?.outputStream?.close()
    }

    fun stopped() = checkNotNull(server).waitFor(15, TimeUnit.SECONDS)

    fun crash() {
        val worker = checkNotNull(server)
        val children = worker.descendants().toList()
        check(children.isNotEmpty())
        worker.destroyForcibly()
        children.forEach { it.destroyForcibly() }
        check(worker.waitFor(10, TimeUnit.SECONDS))
    }

    private fun stopWorker(worker: Process) {
        val descendants = worker.descendants().toList()
        runCatching { worker.outputStream.close() }
        if (!worker.waitFor(10, TimeUnit.SECONDS)) {
            worker.descendants().forEach { child -> child.destroyForcibly() }
            worker.destroyForcibly()
            check(worker.waitFor(5, TimeUnit.SECONDS)) { "Scratch worker did not stop" }
        }
        descendants.filter { it.isAlive }.forEach { it.destroyForcibly() }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try {
            server?.let(::stopWorker)
        } finally {
            stopAdmissionConnection()
            model?.let {
                it.destroy()
                if (!it.waitFor(3, TimeUnit.SECONDS)) it.destroyForcibly()
            }
            reader.shutdownNow()
        }
    }
}
