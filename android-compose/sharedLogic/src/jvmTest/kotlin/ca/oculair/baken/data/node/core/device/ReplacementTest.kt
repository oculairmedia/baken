package ca.oculair.baken.data.node.core.device

import ca.oculair.baken.data.controller.node.iroh.assertOnlyCurrentUserAllowed
import ca.oculair.baken.core.ffi.AddMemberRequest
import ca.oculair.baken.core.ffi.GenesisRequest
import ca.oculair.baken.core.ffi.MemberPreset
import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.core.ffi.signAddMemberOp
import ca.oculair.baken.core.ffi.signGenesisOp
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.BeforeTest
import kotlin.test.Test
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class ReplacementTest {
    @BeforeTest
    fun requireLibrary(): Unit {
        assumeTrue(System.getProperty("bakenCore.libraryDir") != null, "build core-ffi to run this")
        head = genesis.opId
    }

    private val key = randomKey()
    private val genesis by lazy { signGenesisOp(key, GenesisRequest(null, null, ByteArray(16), 0uL)) }
    private val owner by lazy { DevicePins(nodeIdOfSecretKey(randomKey()), nodeIdOfSecretKey(key)) }
    private lateinit var head: String
    private var publications = 0

    private fun fixture(test: (File) -> Unit) {
        val root = Files.createTempDirectory("replace").toFile()
        try {
            test(root)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun host(root: File) = GenerationHost(root, owner, genesis, { key }, { 42L }, { head }) { old, op ->
        assertEquals(head, old)
        head = op.opId
        publications++
    }

    private fun device(root: File) = JoiningDevice.create(Files.createTempDirectory(root.toPath(), "d").toFile(), owner, genesis.opId)

    private fun start(h: GenerationHost, d: JoiningDevice, phase: String): Long {
        val g = h.offer(d.pins, true, deviceRights)
        val shell = d.pins.shell
        h.redeem(g, shell, h.secret(g, shell))
        if (phase != "PAIRED") h.pin(g, shell, d.binding(owner.shell), deviceRights)
        if (phase == "ADDED" || phase == "COMMITTED") h.ensureAdd(g)
        if (phase == "COMMITTED") d.accept(owner.shell, h.commit(g))
        return g
    }

    @Test
    fun legacyRetirement(): Unit = fixture { root ->
        val old = device(root)
        val request = AddMemberRequest(genesis.opId, listOf(head), old.pins.core, MemberPreset.DesktopNode, null, 1uL)
        val add = signAddMemberOp(key, request)
        head = add.opId
        val h = host(root)
        val g = h.importLegacy(old.pins, add)
        assertFailsWith<JoinDenied> { h.importLegacy(old.pins, add) }
        assertFailsWith<JoinDenied> { old.accept(owner.shell, h.snapshot().chain) }
        assertFailsWith<JoinDenied> { h.commit(g) }
        assertEquals("CONSENT_REQUIRED", h.leave(g, false) { true })
        assertEquals("DRAIN_REQUIRED", h.leave(g, true) { false })
        assertEquals("RETIRED", host(root).leave(g, true) { true })
        start(host(root), device(root), "COMMITTED")
        assertEquals(2, publications)
    }

    @Test
    fun cancelIncomplete(): Unit = fixture { root ->
        for (phase in listOf("PAIRED", "PINNED", "ADDED")) {
            val d = device(root)
            val g = start(host(root), d, phase)
            assertEquals("CONSENT_REQUIRED", host(root).leave(g, false) { true })
            assertEquals("RETIRED", host(root).leave(g, true) { true })
            assertEquals("RETIRED", assertFailsWith<JoinDenied> { host(root).resumeGeneration(d.pins.shell) }.outcome)
            assertEquals(if (phase == "ADDED") 2 else 0, publications)
        }
        start(host(root), device(root), "COMMITTED")
    }

    @Test
    fun ownerOnlySecrets(): Unit = fixture { root ->
        val d = JoiningDevice.create(root, owner, genesis.opId)
        val keys = root.resolve("keys")
        val path = keys.toPath()
        val acl = Files.getFileAttributeView(path, AclFileAttributeView::class.java)
        if (acl == null) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(path)))
        } else {
            assertOnlyCurrentUserAllowed(path)
        }
        val h = host(root)
        val g = h.offer(d.pins, true, deviceRights)
        val token = h.secret(g, d.pins.shell)
        val failure = assertFailsWith<JoinDenied> { h.redeem(g, d.pins.shell, token.reversed()) }
        val trace = "$d $h ${h.snapshot()} $failure"
        assertFalse(trace.contains(token) || trace.contains(keys.readText()))
        keys.writeText("!" + keys.readText().drop(1))
        assertFailsWith<JoinDenied> { d.binding(owner.shell) }
    }

    @Test
    fun reserveRevocation(): Unit = fixture { root ->
        val h = host(root)
        repeat(31) {
            val g = start(h, device(root), "COMMITTED")
            assertEquals("RETIRED", h.leave(g, true) { true })
        }
        assertEquals(63, h.snapshot().chain.count { it == '\n' })
        val before = h.snapshot()
        val refusal = assertFailsWith<JoinDenied> { h.offer(device(root).pins, true, deviceRights) }
        assertEquals("HISTORY_FULL", refusal.outcome)
        assertEquals(before, h.snapshot())
    }
}
