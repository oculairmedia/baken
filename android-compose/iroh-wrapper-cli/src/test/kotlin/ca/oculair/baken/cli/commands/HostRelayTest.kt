package ca.oculair.baken.cli.commands

import ca.oculair.baken.data.controller.node.IrohRelayConfig
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.parse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class HostRelayTest {
    private fun parseRelay(vararg args: String, direct: Boolean = false): IrohRelayConfig {
        val command = object : CliktCommand() {
            val urls by hostRelayUrls()
            override fun run() = Unit
        }
        command.parse(args.toList())
        return hostRelayConfig(command.urls, direct)
    }

    @Test
    fun defaultsAndRepeatedOrigins() {
        assertEquals(IrohRelayConfig.Default, parseRelay())
        assertEquals(IrohRelayConfig.Disabled, parseRelay(direct = true))
        val urls = listOf("https://one.example", "https://two.example:444/")
        assertEquals(IrohRelayConfig.Custom(urls), parseRelay("--iroh-relay-url", urls.first(), "--iroh-relay-url", urls.last()))
    }

    @Test
    fun rejectsInvalidOriginsAndDirectOnly() {
        for (url in listOf("http://one.example", "https://", "https://bad host", "https://x:99999", "https://user@x")) {
            assertThrows(UsageError::class.java) { parseRelay("--iroh-relay-url", url) }
        }
        assertThrows(UsageError::class.java) { parseRelay("--iroh-relay-url", "https://one.example", direct = true) }
    }
}
