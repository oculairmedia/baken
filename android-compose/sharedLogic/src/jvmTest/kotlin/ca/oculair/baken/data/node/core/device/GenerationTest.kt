package ca.oculair.baken.data.node.core.device

import ca.oculair.baken.core.ffi.AddMemberRequest
import ca.oculair.baken.core.ffi.GenesisRequest
import ca.oculair.baken.core.ffi.MemberPreset
import ca.oculair.baken.core.ffi.signAddMemberOp
import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.core.ffi.signGenesisOp
import java.io.File
import java.nio.file.Files
import kotlin.test.BeforeTest
import kotlin.test.Test
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal class GenerationTest {
    @BeforeTest
    fun requireLibrary(): Unit {
        assumeTrue(System.getProperty("bakenCore.libraryDir") != null, "build core-ffi to run this")
    }

    private val vectors = generateSequence(File(".").absoluteFile) { it.parentFile }
        .map { it.resolve("docs/reference/contracts/node/device-join-v1.json") }.first(File::isFile)
        .readText().let { Json.parseToJsonElement(it).jsonObject }

    private fun expect(section: String, name: String, result: String) {
        assertEquals(vectors.getValue(section).jsonObject.getValue(name).jsonPrimitive.content, result, name)
    }

    @Test
    fun generationLifecycle(): Unit {
        val root = Files.createTempDirectory("generation").toFile()
        try {
            Trial(root).exercise()
        } finally {
            root.deleteRecursively()
        }
    }

    private inner class Trial(val root: File) {
        val key = ByteArray(32) { 7 }
        val genesis = signGenesisOp(key, GenesisRequest(null, null, ByteArray(16), 0uL))
        val owner = DevicePins("ab".repeat(32), nodeIdOfSecretKey(key))
        var head = genesis.opId
        var now = 0L
        var signer = true
        var online = true
        fun open() = GenerationHost(
            root, owner, genesis, { key.takeIf { signer } }, { now }, { head },
        ) { before, operation ->
            if (online && head == before) head = operation.opId
        }
        val home = root.resolve("desktop").apply { mkdir() }
        val pins = JoiningDevice.create(home, owner, genesis.opId).pins
        fun desktop() = JoiningDevice.reopen(home, owner, genesis.opId, pins)
        var h = open()
        fun deny(name: String, block: () -> Unit) = expect("join", name, assertFailsWith<JoinDenied>(block = block).outcome)

        fun exercise() {
            assertEquals(pins, desktop().pins)
            expect("crashAfter", "keys", "resumeKeys")
            deny("declined") { h.offer(pins, false, deviceRights) }
            deny("extraAdminGrant") { h.offer(pins, true, deviceRights + "admin.full") }
            deny("missingExecuteGrant") { h.offer(pins, true, deviceRights - "node.execute") }
            val expired = h.offer(pins, true, deviceRights)
            deny("occupied") { h.offer(pins, true, deviceRights) }
            deny("wrongShell") { h.secret(expired, owner.shell) }
            now = 300_000L
            deny("inviteAge300s") { h.secret(expired, pins.shell) }
            h = open()
            expect("crashAfter", "invite", h.recovery())
            val g = h.offer(pins, true, deviceRights)

            val token = h.secret(g, pins.shell)
            h.redeem(g, pins.shell, token)
            h = open()
            deny("repeatRedemption") { h.redeem(g, pins.shell, token) }
            val proof = desktop().binding(owner.shell)
            deny("wrongCorePin") { h.pin(g, pins.shell, proof.copy(coreNodeId = owner.core), deviceRights) }
            for (step in listOf("redeem", "pin")) {
                h = open()
                expect("crashAfter", step, h.recovery())
                assertEquals(g, h.resumeGeneration(pins.shell))
                h.pin(g, pins.shell, proof, deviceRights)
            }
            h.ensureAdd(g)
            replay(g, proof)
            retire(g)
            replace(g)
        }

        private fun replay(g: Long, proof: ca.oculair.baken.data.node.info.NodeCoreBinding) {
            val signed = h.snapshot().chain
            val request = AddMemberRequest(
                genesis.opId, listOf(genesis.opId), pins.core, MemberPreset.DesktopNode, null, 0uL,
            )
            val wide = signAddMemberOp(key, request).envelope.toHexString()
            val prefix = signed.substringBeforeLast('\n')
            deny("changedPreset") { desktop().accept(owner.shell, "$prefix\n$wide") }
            val forged = signed.dropLast(1) + if (signed.last() == '0') "1" else "0"
            deny("wrongOwnerSignature") { desktop().accept(owner.shell, forged) }
            for (step in listOf("add", "hostCommit", "desktopCommit", "ack")) {
                h = open()
                expect("crashAfter", step, h.recovery())
                now++
                h.pin(g, pins.shell, proof, deviceRights)
                h.ensureAdd(g)
                val frame = h.commit(g)
                assertEquals(signed, frame)
                if (step != "add") desktop().accept(owner.shell, frame)
                if (step == "desktopCommit" || step == "ack") h.received(g, pins.shell, deviceRights)
            }
            expect("join", "empty", "ACTIVE")
            expect("join", "resumeSamePins", "ACTIVE")
            deny("foreignGenesis") { desktop().accept(owner.shell, "0".repeat(64) + signed.drop(64)) }
            deny("rollbackHead") { desktop().accept(owner.shell, signed.substringBeforeLast('\n')) }
            deny("extraHead") { desktop().accept(owner.shell, signed + "\n" + signed.substringAfterLast('\n')) }
            deny("oversize") { desktop().accept(owner.shell, "0".repeat(524417)) }
            check(home.resolve("keys").delete())
            deny("lostKey") { desktop() }
        }

        private fun retire(g: Long) {
            expect("leave", "declined", h.leave(g, false) { true })
            for (case in listOf("stillHolder", "moveInFlight", "offlineHolder")) {
                expect("leave", case, open().leave(g, true) { false })
            }
            expect("crashAfter", "drainIntent", open().recovery())
            signer = false
            expect("leave", "noSigner", open().leave(g, true) { true })
            expect("crashAfter", "retire", open().recovery())
            signer = true
            online = false
            expect("leave", "unpublishedRevoke", open().leave(g, true) { true })
            expect("crashAfter", "revoke", open().recovery())
            val revoked = open().snapshot().chain
            online = true
            now++
            expect("leave", "drained", open().leave(g, true) { true })
            expect("crashAfter", "publish", open().recovery())
            expect("leave", "repeatLeave", open().leave(g, true) { true })
            assertEquals(revoked, open().snapshot().chain)
            val rejection = assertFailsWith<JoinDenied> { open().resumeGeneration(pins.shell) }
            expect("leave", "reconnectAfterRevoke", rejection.outcome)
        }

        private fun replace(g: Long) {
            val next = JoiningDevice.create(root.resolve("next").apply { mkdir() }, owner, genesis.opId)
            deny("oldShellNewCore") { open().offer(next.pins.copy(shell = pins.shell), true, deviceRights) }
            deny("newShellOldCore") { open().offer(next.pins.copy(core = pins.core), true, deviceRights) }
            h = open()
            val second = h.offer(next.pins, true, deviceRights)
            val shell = next.pins.shell
            h.redeem(second, shell, h.secret(second, shell))
            h.pin(second, shell, next.binding(owner.shell), deviceRights)
            h.ensureAdd(second)
            next.accept(owner.shell, h.commit(second))
            h.received(second, shell, deviceRights)
            expect("join", "replaceAfterRevoke", "ACTIVE")
            deny("oldBootstrap") { h.received(g, pins.shell, deviceRights) }
        }
    }
}
