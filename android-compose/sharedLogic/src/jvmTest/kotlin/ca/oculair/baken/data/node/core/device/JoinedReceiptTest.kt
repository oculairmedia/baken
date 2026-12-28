package ca.oculair.baken.data.node.core.device

import ca.oculair.baken.core.ffi.GenesisRequest
import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.core.ffi.signGenesisOp
import java.nio.file.Files
import kotlin.test.BeforeTest
import kotlin.test.Test
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class JoinedReceiptTest {
    @BeforeTest
    fun requireLibrary(): Unit {
        assumeTrue(System.getProperty("bakenCore.libraryDir") != null, "build core-ffi to run this")
    }

    @Test
    fun createResumesStoredKeysAfterCrash(): Unit {
        val home = java.nio.file.Files.createTempDirectory("join-resume-keys").toFile()
        try {
            val owner = DevicePins("a".repeat(64), "b".repeat(64))
            val genesis = "c".repeat(64)
            val original = JoiningDevice.create(home, owner, genesis)
            val keys = home.resolve("keys").readText()
            check(home.resolve("membership").delete())
            home.resolve(".membership.tmp-00000000-0000-0000-0000-000000000000").writeText("partial")
            assertEquals(original.pins, JoiningDevice.create(home, owner, genesis).pins)
            assertEquals(keys, home.resolve("keys").readText())
        } finally {
            home.deleteRecursively()
        }
    }

    @Test
    fun competingCreatorLeavesFilesAlone(): Unit {
        val home = java.nio.file.Files.createTempDirectory("join-lock").toFile()
        try {
            val lock = home.resolve(".create.lock")
            java.io.RandomAccessFile(lock, "rw").use { file ->
                file.channel.lock().use {
                    val owner = DevicePins("a".repeat(64), "b".repeat(64))
                    assertFailsWith<JoinDenied> { JoiningDevice.create(home, owner, "c".repeat(64)) }
                    assertEquals(listOf(lock.name), home.list()?.toList())
                }
            }
        } finally {
            home.deleteRecursively()
        }
    }

    @Test
    fun activationRequiresCommittedChainAndOriginalKeys(): Unit {
        val dir = Files.createTempDirectory("receipt").toFile()
        try {
            val key = ByteArray(32) { 7 }
            val genesis = signGenesisOp(key, GenesisRequest(null, null, ByteArray(16), 0uL))
            val owner = DevicePins("ab".repeat(32), nodeIdOfSecretKey(key))
            var head = genesis.opId
            val host = GenerationHost(dir, owner, genesis, { key }, { 0L }, { head }) { _, op -> head = op.opId }
            val home = dir.resolve("device").apply { mkdir() }
            val device = JoiningDevice.create(home, owner, genesis.opId)
            assertFails { device.committed(home) }
            val generation = host.offer(device.pins, true, deviceRights)
            val shell = device.pins.shell
            host.redeem(generation, shell, host.secret(generation, shell))
            host.pin(generation, shell, device.binding(owner.shell), deviceRights)
            host.ensureAdd(generation)
            val chain = host.commit(generation)
            device.accept(owner.shell, chain)
            host.received(generation, shell, deviceRights)
            val receipt = device.committed(home)
            assertEquals(chain, receipt.bootstrap.readText())
            assertEquals(device.pins.core, nodeIdOfSecretKey(receipt.key()))
            home.resolve("keys").delete()
            assertFalse(receipt.current())
            assertFails { receipt.key() }
        } finally {
            dir.deleteRecursively()
        }
    }
}
