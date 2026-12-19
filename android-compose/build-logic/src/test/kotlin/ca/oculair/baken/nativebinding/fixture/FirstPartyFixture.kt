@file:Suppress("unused")

package ca.oculair.baken.nativebinding.fixture.firstparty

import ca.oculair.baken.nativebinding.fixture.stray.StrayStruct
import ca.oculair.baken.nativebinding.fixture.uniffi.FakeRustBuffer
import com.sun.jna.Library

// First-party code, for NativeBindingCoverageTest.

/** Its own Library for a system DLL: registered without being declared. */
interface OwnDllApi : Library

class UsesStray {
    fun make(): Any = StrayStruct()
}

/** Calls [FakeLibReturningStray.make] and keeps the result as Any: the struct is named only in the call's descriptor. */
class CallsLibraryReturningStray(private val library: ca.oculair.baken.nativebinding.fixture.uniffi.FakeLibReturningStray) {
    fun call(): Any = library.make()
}

class UsesBinding {
    fun make(): Any = FakeRustBuffer()
}

/** A Library whose method takes an undeclared Structure: the type appears only in the descriptor. */
interface OwnDllTakingStray : Library {
    fun consume(value: ca.oculair.baken.nativebinding.fixture.stray.DescriptorOnlyStruct)
}
