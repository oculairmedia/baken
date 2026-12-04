@file:Suppress("unused", "FunctionName")

package com.letta.mobile.nativebinding.fixture.uniffi

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Structure

// The shapes of a UniFFI binding, for NativeBindingCoverageTest: this package is the test surface's
// declared JNA binding.

/** A buffer whose by-value form is not named ByValue: coverage must follow the type, not the name. */
open class FakeRustBuffer : Structure() {
    @JvmField var len: Long = 0

    override fun getFieldOrder(): List<String> = listOf("len")

    class UniffiByValue : FakeRustBuffer(), Structure.ByValue
}

/** A foreign-future completion: native code calls it with a by-value Structure argument. */
interface FakeFutureComplete : Callback {
    fun callback(callbackData: Long, result: FakeRustBuffer.UniffiByValue)
}

object FakeFutureCompleteImpl : FakeFutureComplete {
    override fun callback(callbackData: Long, result: FakeRustBuffer.UniffiByValue) = Unit
}

interface FakeLib : Library

/** A declared Library that hands back a Structure no binding declares. */
interface FakeLibReturningStray : Library {
    fun make(): com.letta.mobile.nativebinding.fixture.stray.MemberDescriptorOnlyStruct
}

/** Direct mapping: native methods registered by name. */
object FakeDirectLib {
    external fun uniffi_fake_fn_call(): Int
}

/** Ordinary code in the binding package: native code never reaches it. */
class FakeConverter {
    fun lift(value: Long): Long = value
}

/** A handle type: JNA creates it through its no-argument constructor when a call returns one. */
class FakeHandle : com.sun.jna.PointerType()
