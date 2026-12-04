@file:Suppress("unused")

package com.letta.mobile.nativebinding.fixture.stray

import com.sun.jna.Structure

// A third-party Structure that no binding declares, for NativeBindingCoverageTest.
open class StrayStruct : Structure() {
    @JvmField var value: Int = 0

    override fun getFieldOrder(): List<String> = listOf("value")
}

/** Undeclared too, and named by first-party code only in a method signature, never by a class constant. */
open class DescriptorOnlyStruct : Structure() {
    @JvmField var value: Int = 0

    override fun getFieldOrder(): List<String> = listOf("value")
}
