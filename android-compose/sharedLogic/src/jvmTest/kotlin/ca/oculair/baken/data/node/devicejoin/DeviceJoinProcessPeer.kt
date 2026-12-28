package ca.oculair.baken.data.node.devicejoin

import ca.oculair.baken.core.ffi.GenesisRequest
import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.core.ffi.signGenesisOp
import ca.oculair.baken.data.node.core.device.DeviceJoinDesktop
import ca.oculair.baken.data.node.core.device.DeviceJoinHost
import ca.oculair.baken.data.node.core.device.DeviceJournal
import ca.oculair.baken.data.node.core.device.DevicePins
import ca.oculair.baken.data.node.core.device.GenerationHost
import ca.oculair.baken.data.node.core.device.JoiningDevice
import ca.oculair.baken.data.node.core.device.deviceRights
import ca.oculair.baken.data.node.core.device.recovery
import ca.oculair.baken.data.node.core.device.snapshot
import ca.oculair.baken.data.node.info.NodeCoreBinding
import ca.oculair.baken.data.transport.iroh.JoinLoopback
import java.io.File
import java.security.SecureRandom
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/** Subprocess entry point exists only on the test classpath. */
internal object DeviceJoinProcessPeer {
    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        val home = File(args[1])
        if (args[0] == "host") host(home) else desktop(home, DevicePins(args[2], args[3]), args[4], args.getOrNull(5))
    }

    private suspend fun host(home: File) {
        val key = seed(home.resolve("core"))
        val shell = seed(home.resolve("shell"))
        val owner = DevicePins(nodeIdOfSecretKey(shell), nodeIdOfSecretKey(key))
        val genesis = signGenesisOp(key, GenesisRequest(null, null, ByteArray(16), 0uL))
        val store = home.resolve("store").apply { mkdirs() }
        val head = store.resolve("head").apply { if (!exists()) writeText(genesis.opId) }
        val operations = store.resolve("operations").apply { if (!exists()) writeText("") }
        var cut: String? = null
        val signer = { pauseAt(cut, "retire"); key }
        val host = GenerationHost(home, owner, genesis, signer, System::currentTimeMillis, { head.readText() }) { parent, op ->
            check(head.readText() == parent)
            pauseAt(cut, "add")
            pauseAt(cut, "revoke")
            operations.appendText(op.opId + "\n")
            head.writeText(op.opId)
            pauseAt(cut, "publish")
        }
        JoinLoopback.bind(shell, listOf(DEVICE_JOIN, DEVICE_RESUME)) { endpoint ->
            report("host ${owner.shell} ${owner.core} ${genesis.opId} ${endpoint.ticket()}")
            report("recovery ${host.recovery()}")
            commands { fields ->
                when (fields[0]) {
                    "offer" -> report("offer ${host.offer(DevicePins(fields[1], fields[2]), true, deviceRights)}")
                    "leave" -> {
                        cut = fields.getOrNull(2)
                        report(host.leave(fields[1].toLong(), true) { pauseAt(cut, "drainIntent"); true })
                    }
                    "operations" -> report("operations ${operations.readLines().size}")
                    "recover" -> report("recovery ${host.recovery()}")
                    "listen", "cut" -> {
                        cut = fields.getOrNull(3)
                        val result = abortable(cut == "abortable") {
                            endpoint.accept { wire ->
                                serveDeviceJoin(wire, fields[1], fields[2].toLongOrNull(), deviceRights, CutHost(host, cut),
                                    onActive = { report("active ${host.snapshot().head} ${operations.readLines().size}") })
                            }
                        }
                        report("result $result")
                    }
                    else -> error("Unknown host command")
                }
            }
        }
    }

    private suspend fun desktop(home: File, owner: DevicePins, genesis: String, cut: String?) {
        val store = home.resolve("store").apply { mkdirs() }
        val receipt = store.resolve("membership")
        val device = if (receipt.exists()) {
            val saved = Json.decodeFromString<DeviceJournal>(receipt.readText())
            JoiningDevice.reopen(store, owner, genesis, checkNotNull(saved.peer))
        } else {
            JoiningDevice.create(store, owner, genesis)
        }
        val shell = store.resolve("keys").readText().take(64).hexToByteArray()
        JoinLoopback.bind(shell) { endpoint ->
            report("desktop ${device.pins.shell} ${device.pins.core}")
            pauseAt(cut, "keys")
            commands { fields ->
                check(fields[0] == "dial")
                val boundary = fields.getOrNull(3)
                val member = CutDesktop(device, boundary)
                val result = abortable(boundary == "abortable") {
                    endpoint.dial(fields[2], fields[1]) { wire ->
                        connectDeviceJoin(wire, owner.shell, member, onActive = {
                            val saved = Json.decodeFromString<DeviceJournal>(receipt.readText())
                            report("active ${saved.head}")
                            check(readln() == "disconnect")
                            wire.close()
                        }, onClose = {})
                    }
                }
                report("result $result")
            }
        }
    }

    private suspend fun abortable(enabled: Boolean, run: suspend () -> String): String {
        if (!enabled) return run()
        return coroutineScope {
            val pending = async { run() }
            check(withContext(Dispatchers.IO) { readln() } == "abort")
            pending.cancelAndJoin()
            "PENDING"
        }
    }

    private class CutDesktop(private val device: DeviceJoinDesktop, private val cut: String?) : DeviceJoinDesktop by device {
        override fun accept(authenticatedShell: String, bootstrap: String) {
            device.accept(authenticatedShell, bootstrap)
            pauseAt(cut, "desktopCommit")
        }
    }

    private class CutHost(private val host: DeviceJoinHost, private val cut: String?) : DeviceJoinHost by host {
        override fun secret(generation: Long, authenticatedShell: String): String =
            host.secret(generation, authenticatedShell).also { pauseAt(cut, "invite") }

        override fun redeem(generation: Long, authenticatedShell: String, secret: String) {
            host.redeem(generation, authenticatedShell, secret)
            pauseAt(cut, "redeem")
        }

        override fun pin(generation: Long, authenticatedShell: String, binding: NodeCoreBinding, rights: Set<String>) {
            host.pin(generation, authenticatedShell, binding, rights)
            pauseAt(cut, "pin")
        }

        override fun commit(generation: Long): String = host.commit(generation).also { pauseAt(cut, "hostCommit") }

        override fun received(generation: Long, authenticatedShell: String, rights: Set<String>) {
            host.received(generation, authenticatedShell, rights)
            pauseAt(cut, "ack")
        }
    }

    private fun pauseAt(cut: String?, boundary: String) {
        if (cut == boundary) {
            report("cut $boundary")
            check(readln() == "continue")
        }
    }

    private suspend fun commands(command: suspend (List<String>) -> Unit) {
        while (true) {
            val line = readlnOrNull() ?: return
            if (line == "exit") return
            command(line.split(' '))
        }
    }

    private fun seed(file: File): ByteArray {
        if (!file.exists()) file.writeBytes(ByteArray(32).also(SecureRandom()::nextBytes))
        return file.readBytes()
    }

    private fun report(message: String) {
        println("DJ $message")
        System.out.flush()
    }
}
