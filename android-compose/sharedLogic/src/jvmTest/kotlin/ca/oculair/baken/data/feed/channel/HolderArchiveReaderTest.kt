package ca.oculair.baken.data.feed.channel

import ca.oculair.baken.data.timeline.TimelineRemotePageException
import ca.oculair.baken.data.transport.api.IChannelTransport
import java.lang.reflect.Proxy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class HolderArchiveReaderTest {
    @Test
    fun wrapsTransportFailureWithoutWrappingCancellation() = runTest {
        val failure = IllegalStateException("disconnected")
        val wrapped = assertFailsWith<TimelineRemotePageException.Transport> { archiveReader(throwing(failure))("/archive") }
        assertSame(failure, wrapped.cause)
        val cancelled = CancellationException("closed")
        assertSame(cancelled, assertFailsWith<CancellationException> { archiveReader(throwing(cancelled))("/archive") })
    }

    private fun throwing(failure: Exception): IChannelTransport = IChannelTransport::class.java.let { type ->
        type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, _, _ -> throw failure })
    }
}
