package com.letta.mobile.data.pairing.nearby

import computer.iroh.Endpoint
import computer.iroh.EndpointOptions
import computer.iroh.presetMinimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest

class NativeRuntimeTest {
    @Test
    fun packagedLinuxNativeLibraryBindsAndShutsDownOffline() = runTest {
        val resource = checkNotNull(javaClass.classLoader.getResource("linux-x86-64/libiroh_ffi.so"))
        assertEquals("jar", resource.protocol)
        Endpoint.bind(EndpointOptions(preset = presetMinimal(), bindAddr = "127.0.0.1:0")).use { endpoint ->
            try {
                endpoint.id().use { assertEquals(32, it.toBytes().size) }
            } finally {
                endpoint.shutdown()
            }
        }
    }
}
