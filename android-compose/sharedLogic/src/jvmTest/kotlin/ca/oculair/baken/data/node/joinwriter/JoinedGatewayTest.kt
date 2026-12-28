package ca.oculair.baken.data.node.joinwriter

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails

class JoinedGatewayTest {
    @Test
    fun syntheticGateway() {
        val home = Files.createTempDirectory("gateway")
        try {
            JoinedRoot.open(home, create = true).use { root ->
                checkGateway(root)
            }
        } finally {
            home.toFile().deleteRecursively()
        }
    }

    private fun checkGateway(root: JoinedRoot) {
        val config = root.path.resolve("gateway")
        fun configure(url: String): Map<String, String> {
            Files.deleteIfExists(config)
            root.installGateway(url, "fake")
            return root.environment()
        }
        for (host in listOf("10.0.0.1", "172.31.1.1", "192.168.0.7", "[fd12::1]", "[fc00::1]", "[::1]")) {
            val url = "http://$host:4000"
            val env = configure(url)
            for (provider in listOf("OPENAI", "LMSTUDIO")) {
                assertEquals(url, env["${provider}_BASE_URL"])
                assertEquals("fake", env["${provider}_API_KEY"])
            }
        }
        configure("https://example.org")
        for (host in listOf("localhost", "10.1", "010.0.0.1", "172.32.0.1", "192.169.1.1", "[fe80::1]", "8.8.8.8")) {
            assertFails { configure("http://$host:4000") }
        }
    }
}
