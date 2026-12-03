@file:Suppress("unused")

package com.letta.mobile.nativebinding.fixture.firstparty

import com.letta.mobile.nativebinding.fixture.stray.StrayStruct
import com.letta.mobile.nativebinding.fixture.uniffi.FakeRustBuffer
import com.sun.jna.Library

// First-party code, for NativeBindingCoverageTest.

/** Its own Library for a system DLL: registered without being declared. */
interface OwnDllApi : Library

class UsesStray {
    fun make(): Any = StrayStruct()
}

class UsesBinding {
    fun make(): Any = FakeRustBuffer()
}
