package ca.oculair.baken.wrapper

import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.parse
import java.io.ByteArrayInputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class ManagedTrialCliTest {
    @Test
    fun packagedCommandDeniesMalformedInstallerFrames() {
        val original = System.`in`
        try {
            for (frame in listOf("runtime-host-v2\n", "x".repeat(4096), "runtime-host-v3-trial-v1\nlegacy\n")) {
                System.setIn(ByteArrayInputStream(frame.toByteArray()))
                val denial = assertThrows(UsageError::class.java) {
                    buildIrohWrapperCli().parse(listOf("app-server-managed-trial-v1"))
                }
                assertEquals("Invalid managed trial installer request", denial.message)
            }
        } finally {
            System.setIn(original)
        }
    }

    @Test
    fun packagedCommandDeniesMissingInstallerRequest() {
        val original = System.`in`
        try {
            System.setIn(ByteArrayInputStream(byteArrayOf()))
            val denial = assertThrows(UsageError::class.java) {
                buildIrohWrapperCli().parse(listOf("app-server-managed-trial-v1"))
            }
            assertEquals("Invalid managed trial installer request", denial.message)
        } finally {
            System.setIn(original)
        }
    }
}
