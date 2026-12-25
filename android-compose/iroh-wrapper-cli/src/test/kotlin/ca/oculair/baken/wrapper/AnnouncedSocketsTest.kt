package ca.oculair.baken.wrapper

import ca.oculair.baken.cli.commands.announcedSockets
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class AnnouncedSocketsTest {
    @Test
    fun repeatedAndCommaSeparatedLiterals() {
        assertEquals(emptyList<String>(), announcedSockets(emptyList(), "0"))
        assertEquals(
            listOf("192.0.2.1:1", "[2001:db8::1]:65535", "[2001:db8::2]:8"),
            announcedSockets(listOf("192.0.2.1:1,2001:db8::1", "[2001:db8::2]:8"), "65535"),
        )
    }

    @Test
    fun rejectsInvalidAnnouncements() {
        listOf(
            "localhost", "0.0.0.0", "::", "127.0.0.2", "::1", "ff02::1", "224.0.0.1", "bad::bad::bad",
            "192.0.2.1:0", "[2001:db8::1]:65536", "192.0.2.256", "192.0.2.1:",
        ).forEach { value ->
            assertThrows(IllegalArgumentException::class.java) { announcedSockets(listOf(value), "123") }
        }
        assertThrows(IllegalArgumentException::class.java) { announcedSockets(List(9) { "192.0.2.1" }, "1") }
        assertThrows(IllegalArgumentException::class.java) { announcedSockets(listOf("192.0.2.1"), "0") }
    }
}
