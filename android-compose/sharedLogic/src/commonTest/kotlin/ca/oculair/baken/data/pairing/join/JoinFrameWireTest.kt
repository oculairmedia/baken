package ca.oculair.baken.data.pairing.join

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class JoinFrameWireTest {
    @Test
    fun encodesEveryFrameWithTheExistingWireDiscriminator() {
        val frames = listOf(
            JoinFrame.Welcome("abc", "def") to """{"t":"welcome","nonce":"abc","host_nonce":"def"}""",
            JoinFrame.Admitted() to """{"t":"admitted"}""",
            JoinFrame.Refused to """{"t":"refused"}""",
            JoinFrame.Mismatch to """{"t":"mismatch"}""",
        )
        frames.forEach { (frame, json) ->
            assertEquals(json, JoinFrame.encode(frame))
            assertEquals(frame, JoinFrame.decode(json))
        }
    }

    @Test
    fun decodesTheRustWelcomeFixtureAndRejectsUnknownFrames() {
        val rustWelcome = """{"t":"welcome","nonce":"abc","host_nonce":"def"}"""
        assertEquals(JoinFrame.Welcome("abc", "def"), JoinFrame.decode(rustWelcome))
        assertEquals(JoinFrame.Admitted(), JoinFrame.decode("""{"t":"admitted","future":true}"""))
        assertNull(JoinFrame.decode("""{"t":"unknown"}"""))
    }
}
