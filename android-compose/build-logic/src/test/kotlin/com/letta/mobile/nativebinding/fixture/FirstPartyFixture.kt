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

/** Calls [FakeLibReturningStray.make] and keeps the result as Any: the struct is named only in the call's descriptor. */
class CallsLibraryReturningStray(private val library: com.letta.mobile.nativebinding.fixture.uniffi.FakeLibReturningStray) {
    fun call(): Any = library.make()
}

class UsesBinding {
    fun make(): Any = FakeRustBuffer()
}

/** A Library whose method takes an undeclared Structure: the type appears only in the descriptor. */
interface OwnDllTakingStray : Library {
    fun consume(value: com.letta.mobile.nativebinding.fixture.stray.DescriptorOnlyStruct)
}
