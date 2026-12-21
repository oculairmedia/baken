package ca.oculair.baken.data.node.scratch.live

import ca.oculair.baken.core.ffi.AddMemberRequest
import ca.oculair.baken.core.ffi.GenesisRequest
import ca.oculair.baken.core.ffi.MemberPreset
import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.core.ffi.signAddMemberOp
import ca.oculair.baken.core.ffi.signGenesisOp
import ca.oculair.baken.data.controller.node.iroh.FileIrohSecretKeyStore
import ca.oculair.baken.data.controller.node.iroh.IrohSecretKeyStores
import ca.oculair.baken.data.node.core.forCoreEndpoint
import ca.oculair.baken.data.node.core.parsePeerAddress
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

internal class ScratchPair : AutoCloseable {
    private val trial = Files.createTempDirectory(project.resolve("android-compose/build").toPath(), "scratch-").toFile()
    val host = Member(trial.resolve("host"))
    val desktop = Member(trial.resolve("desktop"))

    suspend fun start() {
        val owner = host.prepare()
        val target = desktop.prepare()
        val genesis = signGenesisOp(owner, GenesisRequest("Host", "scratch", ByteArray(16).also(SecureRandom()::nextBytes), 0uL))
        val request = AddMemberRequest(
            genesis.opId, listOf(genesis.opId), nodeIdOfSecretKey(target), MemberPreset.DesktopNode, "Desktop", 1uL,
        )
        val admission = signAddMemberOp(owner, request)
        val lines = listOf(genesis.opId, genesis.envelope.toHexString(), admission.envelope.toHexString())
        trial.resolve("membership").writeText(lines.joinToString("\n"))
        host.start()
        desktop.start()
        val patches = host.dir.resolve("lcp-patches.status").readText()
        check("skipped=0 " in patches && patches == desktop.dir.resolve("lcp-patches.status").readText())
        host.command("connect ${desktop.dir.resolve("core.peer").readText()}")
        host.command("online ${desktop.id}")
        desktop.command("online ${host.id}")
    }

    override fun close() {
        try { desktop.close() } finally { host.close() }
    }
}

private val project get() = File(checkNotNull(System.getProperty("scratch.root")))
private val library get() = project.resolve("core/target/debug/libbaken_core.so")
private val patches get() = project.resolve("scripts/appserver/runtime-patches")

internal class Member(val dir: File) : AutoCloseable {
    val clientKey = IrohSecretKeyStores.generateKeyBytes()
    val id get() = dir.resolve("identity").readText()
    val backend get() = File(dir.resolve("backend.path").readText())
    val log = dir.resolve("prompts")
    private var server: Process? = null
    private var model: Process? = null
    private val reader = Executors.newSingleThreadExecutor()
    private val port = ServerSocket(0).use { it.localPort }
    private val url = "http://127.0.0.1:$port/v1"

    suspend fun prepare(): ByteArray {
        System.setProperty("uniffi.component.baken_core.libraryOverride", library.path)
        check(dir.mkdirs())
        val secret = FileIrohSecretKeyStore(dir.resolve("shell.key").path).forCoreEndpoint(true).loadOrCreate()
        dir.resolve("identity").writeText(nodeIdOfSecretKey(secret))
        dir.resolve("client.id").writeText(nodeIdOfSecretKey(clientKey))
        patches.resolve("mods/profile-provider.mjs").copyTo(dir.resolve("config/mods/profile-provider.mjs"))
        dir.resolve("profiles.json").writeText("""{"check":{"name":"Scratch","contextWindow":32768,"maxTokens":1024}}""")
        dir.resolve("bindings.json").writeText("""{"check":{"handle":"lmstudio/ci/move-check"}}""")
        dir.resolve("auth.json").writeText(
            """{"version":1,"providers":{"lc-lmstudio":{"id":"local-provider-lc-lmstudio","name":"lc-lmstudio",
                "provider_type":"lmstudio","provider_category":"byok","auth":{"type":"api","key":"lm-studio"},"base_url":"$url"}}}""",
        )
        return secret
    }

    fun start() {
        val fake = process(System.getProperty("scratch.node"), project.resolve("scripts/embedded-runtime/fake-llm.cjs").path)
        fake.environment().putAll(mapOf(
            "FAKE_LLM_MOVE_CHECK" to "1", "FAKE_LLM_PORT" to port.toString(), "FAKE_LLM_LOG" to log.path,
            "FAKE_LLM_MODEL" to "ci/move-check",
        ))
        val child = fake.redirectErrorStream(true).start()
        model = child
        val banner = reader.submit<String> { child.inputReader().readLine() }.get(10, TimeUnit.SECONDS)
        check(banner == "fake llm on 127.0.0.1:$port")
        val worker = process(
            File(System.getProperty("java.home"), "bin/java").path, "-Duser.home=$dir", "-Dbaken.coreNode=network",
            "-Dcompose.application.resources.dir=${library.parent}", "-cp", System.getProperty("scratch.classpath"),
            ScratchWorker::class.java.name, dir.path,
        )
        worker.environment().putAll(runtimeEnvironment())
        server = worker.redirectError(dir.resolve("worker.log")).start()
        expect("ready")
        check(parsePeerAddress(dir.resolve("core.peer").readText()).nodeId == id)
    }

    private fun process(vararg args: String) = ProcessBuilder(*args).directory(dir).apply {
        environment().clear()
        environment()["PATH"] = File(System.getProperty("scratch.node")).parent + ":/usr/bin:/bin"
        environment()["HOME"] = dir.path
    }

    private fun runtimeEnvironment() = mapOf(
        "LETTA_CLI_PATH_REAL" to project.resolve("android-compose/build/pinned/runtime/node_modules/@letta-ai/letta-code/letta.js").path,
        "NODE_OPTIONS" to "--import=${patches.resolve("letta-code-patch-register.mjs").toURI()}",
        "LETTA_PATCH_STATUS_FILE" to dir.resolve("lcp-patches.status").path,
        "LETTA_CONFIG_DIR" to dir.resolve("config").path,
        "LETTA_LOCAL_BACKEND_EXPERIMENTAL" to "1", "LETTA_LOCAL_BACKEND_EXECUTOR" to "pi",
        "LETTA_MODEL_PROFILES" to dir.resolve("profiles.json").path,
        "LETTA_MODEL_PROFILE_BINDINGS" to dir.resolve("bindings.json").path,
        "LMSTUDIO_BASE_URL" to url, "LMSTUDIO_API_KEY" to "lm-studio",
        "GIT_AUTHOR_NAME" to "Trial", "GIT_COMMITTER_NAME" to "Trial",
        "GIT_AUTHOR_EMAIL" to "trial@example.invalid", "GIT_COMMITTER_EMAIL" to "trial@example.invalid",
    )

    private fun expect(event: String) {
        val input = checkNotNull(server).inputReader()
        val receipt = reader.submit<String?> {
            generateSequence(input::readLine).firstOrNull { it.startsWith("SCRATCH ") }
        }.get(75, TimeUnit.SECONDS)
        check(receipt == "SCRATCH $event") { "${dir.name}: no $event; see ${dir.resolve("worker.log")}" }
    }

    suspend fun command(line: String) = runInterruptible(Dispatchers.IO) {
        checkNotNull(server).outputWriter().apply { write("$line\n"); flush() }
        expect("done")
    }

    fun crash() {
        val worker = checkNotNull(server)
        val children = worker.descendants().toList()
        check(children.isNotEmpty())
        worker.destroyForcibly()
        children.forEach { it.destroyForcibly() }
        check(worker.waitFor(10, TimeUnit.SECONDS))
    }

    override fun close() {
        try {
            server?.let {
                it.outputStream.close()
                if (!it.waitFor(10, TimeUnit.SECONDS)) it.destroy()
            }
        } finally {
            model?.destroy()
            reader.shutdownNow()
        }
    }
}
