package ca.oculair.baken.data.node.scratch.live

import ca.oculair.baken.data.controller.node.iroh.FilePairedPeerStore
import ca.oculair.baken.data.node.core.enrollment.DesktopAuthority
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.condition.EnabledIfSystemProperty

@EnabledIfSystemProperty(named = "scratch.root", matches = ".+")
class ScratchInviteTest {
    @Test
    fun durableAdmission() = runBlocking {
        withTimeout(3.minutes) {
            ScratchPair().use { pair ->
                pair.start()
                val root = pair.host.dir.parentFile
                val devices = FilePairedPeerStore(root.resolve("peers.json").toPath())
                assertEquals(1, devices.list().size)
                val receipt = File(root, "receipt.json").readText()
                assertTrue(pair.desktop.id in receipt)
                assertTrue(devices.list().single().nodeId in receipt)
                val contract = File(System.getProperty("scratch.root"), "docs/reference/contracts/node/pairing-enrollment-v1.json")
                val desktop = Json.parseToJsonElement(contract.readText()).jsonObject.getValue("desktop").jsonObject
                val capabilities = desktop.getValue("capabilities").jsonArray.map { it.jsonPrimitive.content }.toSet()
                assertEquals(DesktopAuthority.DESKTOP_CAPABILITIES, capabilities)
                assertEquals(desktop.getValue("bootstrapLines").jsonPrimitive.int, root.resolve("membership").readLines().size)
                pair.invitation.revokeAndReconnect()
                assertEquals(1, pair.invitation.withdrawals)
                assertTrue(devices.list().isEmpty())
            }
        }
    }
}
