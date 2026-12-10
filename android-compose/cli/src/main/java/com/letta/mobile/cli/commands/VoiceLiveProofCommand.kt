package com.letta.mobile.cli.commands

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.options.convert
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.int
import com.letta.mobile.data.serialization.LettaJson
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** What `setup` leaves for `run` and `cleanup`: the scratch agent and what its identity should digest to. */
@Serializable
internal data class ProofSession(
    val agentId: String,
    val agentName: String,
    val expectedDigest: String,
    val builds: List<ProofBuild>,
)

/** One wrapper under test as the session knows it. */
@Serializable
internal data class ProofBuild(val label: String, val url: String, val directory: String)

/**
 * `voice-live-proof`: places real live-voice calls through a wrapper the way the app does (a paired device, the wrapper's admin
 * methods, the `/letta/voice-live/1` stream) and checks each call's wire behaviour. Phases:
 *
 *  - `setup`: on each wrapper under test (a second process with its own temporary state), turn on the voice consent grant,
 *    pair this tool's device through a one-time invite, and create the scratch agent once on the real App Server.
 *  - `run`: interleave calls across the wrappers on the chosen clips, check each, append one line per call to the results file.
 *  - `cleanup`: delete the scratch agent.
 *
 * Nothing here touches a production wrapper's store: every state path it writes is the wrapper-under-test's own.
 */
internal class VoiceLiveProofCommand : CliktCommand(name = "voice-live-proof") {
    override fun help(context: Context): String =
        "Place real live-voice calls through second wrapper processes and check each call (setup | run | cleanup)."

    private val phase by option("--phase", help = "setup, run or cleanup.").choice("setup", "run", "cleanup").required()
    private val out by option("--out", help = "Results directory (session.json and calls.jsonl live here).").default("/tmp/voice-proof/results")
    private val builds by option("--build", help = "label=url=dir of a wrapper under test; repeat (order is the interleave order).")
        .convert { BuildArg.parse(it) { message -> fail(message) } }.multiple()
    private val adminTokenFile by option("--admin-token-file", help = "File with the bearer token the wrappers under test were started with.")
        .default("/tmp/voice-proof/token")
    private val clipsDir by option("--clips-dir", help = "Directory of the recorded clips.").default("/opt/stacks/minicpm-duplex-poc/fixtures/en")
    private val clips by option("--clips", help = "Comma-separated first-turn clips (without .wav).").default("en_chat,h_chat")
    private val secondClip by option("--second-clip", help = "The clip of every call's second turn (without .wav).").default("en_time")
    private val callsPerCell by option("--calls-per-cell", help = "Valid calls wanted per build per clip.").int().default(3)
    private val extraAttempts by option("--extra-attempts", help = "Extra attempts allowed per build per clip for invalid calls.").int().default(2)
    private val idleWaitMs by option("--idle-wait-ms", help = "How long to wait for the voice engine to be free before a call.").int().default(300_000)
    private val agentName by option("--agent-name", help = "Name of the scratch agent.").default("voice-proof-agent")
    private val agentModel by option("--agent-model", help = "Model handle of the scratch agent.").default("lmstudio/vibe-deepseek-v4-1-flash")
    private val onlyCalls by option("--max-calls", help = "Stop after this many calls (0 = no limit); for a smoke run.").int().default(0)

    private val adapterJournal: () -> String = ::adapterJournal

    override fun run() = runBlocking {
        val dir = File(out).also { it.mkdirs() }
        val under = builds.map { BuildUnderTest(it.label, it.url, File(it.directory)) }
        if (under.isEmpty()) throw UsageError("--build is required")
        val admin = File(adminTokenFile).readText().trim()
        when (phase) {
            "setup" -> setup(dir, under, admin)
            "run" -> runCalls(dir, under)
            else -> cleanup(dir, under, admin)
        }
    }

    private suspend fun setup(dir: File, under: List<BuildUnderTest>, admin: String) {
        val agent = createAgent(under.first(), admin)
        val digest = ContextEvidenceReader(File("/dev/null"), adapterJournal).expectedDigest(agentName, DESCRIPTION)
        under.forEach { pair(it, admin, agent) }
        val session = ProofSession(agent, agentName, digest, under.map { ProofBuild(it.label, it.url, it.directory.path) })
        File(dir, SESSION_FILE).writeText(LettaJson.persisted.encodeToString(ProofSession.serializer(), session))
        echo("setup ok: builds=${under.joinToString { it.label }} agent=$agent")
    }

    private suspend fun createAgent(build: BuildUnderTest, admin: String): String {
        val peer = adminPeer(build, admin)
        try {
            val body = buildJsonObject {
                put("name", agentName)
                put("description", DESCRIPTION)
                put("model", agentModel)
                put("tags", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(SCRATCH_TAG)) })
            }
            val reply = peer.call("agent.create", body)
            if (!reply.success) throw UsageError("agent.create failed: ${reply.error}")
            return reply.result?.jsonObject?.get("id")?.jsonPrimitive?.content ?: throw UsageError("agent.create returned no id")
        } finally {
            peer.close()
        }
    }

    /** Grants voice consent on [build]'s own store, then pairs this tool's device (its own key under the build's directory). */
    private suspend fun pair(build: BuildUnderTest, admin: String, agent: String) {
        val peer = adminPeer(build, admin)
        val invite: String
        try {
            val grants = buildJsonObject {
                put("contract_version", 1)
                put("base_url", PLACEHOLDER_SPEECH_URL)
                put("grants", buildJsonObject { put("audio_for_transcription", true); put("text_for_synthesis", true) })
            }
            val set = peer.call("voice.setup.set", grants)
            if (!set.success) throw UsageError("voice.setup.set failed on ${build.label}: ${set.error}")
            val minted = peer.call(
                "pair.invite.create",
                buildJsonObject { put("name", "voice-proof"); put("role", "chat"); put("agent_ids", agent); put("ttl_ms", INVITE_TTL_MS) },
            )
            invite = minted.result?.jsonObject?.get("invite")?.jsonPrimitive?.content ?: throw UsageError("no invite on ${build.label}")
        } finally {
            peer.close()
        }
        val device = ProofPeer(build, deviceKey(build))
        try {
            device.connect(token = invite)
        } finally {
            device.close()
        }
        echo("paired ${build.label}")
    }

    private fun deviceKey(build: BuildUnderTest) = File(build.directory, "key/device-proof.key")

    private suspend fun adminPeer(build: BuildUnderTest, admin: String): ProofPeer {
        val key = File(build.directory, "key/admin-proof.key")
        return ProofPeer(build, key).also { it.connect(token = admin) }
    }

    private suspend fun cleanup(dir: File, under: List<BuildUnderTest>, admin: String) {
        val session = LettaJson.persisted.decodeFromString(ProofSession.serializer(), File(dir, SESSION_FILE).readText())
        val peer = adminPeer(under.first(), admin)
        try {
            val reply = peer.call("agent.delete", buildJsonObject { put("agent_id", session.agentId) })
            echo("agent.delete ${if (reply.success) "ok" else "failed: ${reply.error}"}")
        } finally {
            peer.close()
        }
    }

    private suspend fun runCalls(dir: File, under: List<BuildUnderTest>) {
        val session = LettaJson.persisted.decodeFromString(ProofSession.serializer(), File(dir, SESSION_FILE).readText())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val peers = under.associateWith { ProofPeer(it, deviceKey(it)) }
        try {
            peers.forEach { (build, peer) -> peer.connect(); check(peer.hasVoiceV2()) { "${build.label} lacks voice v2" }; check(peer.selectDevice()) }
            val plan = CallPlan(under.map { it.label }, clips.split(',').map(String::trim), callsPerCell, extraAttempts)
            val runner = ProofRun(dir, session, scope, ProofClips(File(clipsDir), secondClip), AdapterHealth(), idleWaitMs.toLong(), adapterJournal)
            runner.execute(plan, under.associateBy { it.label }, peers.mapKeys { it.key.label }, onlyCalls)
        } finally {
            peers.values.forEach { it.close() }
            scope.cancel()
        }
    }

    private companion object {
        const val SESSION_FILE = "session.json"
        const val SCRATCH_TAG = "baken:voice-proof"
        const val DESCRIPTION = "A proof agent for voice call checks. It keeps its answers short."
        const val PLACEHOLDER_SPEECH_URL = "http://127.0.0.1:9"
        const val INVITE_TTL_MS = 600_000L
    }
}

/** The `--build label=url=dir` option's parsed value. The url may itself contain `=`-free text only, so the first two `=` split. */
internal class BuildArg(val label: String, val url: String, val directory: String) {
    companion object {
        fun parse(text: String, fail: (String) -> Nothing): BuildArg {
            val parts = text.split('=', limit = PARTS)
            if (parts.size != PARTS || parts.any { it.isBlank() }) fail("--build must be label=url=dir, got a different shape")
            return BuildArg(parts[0], parts[1], parts[2])
        }

        private const val PARTS = 3
    }
}
