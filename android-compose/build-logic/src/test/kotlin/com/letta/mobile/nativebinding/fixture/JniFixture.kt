@file:Suppress("unused")

package com.letta.mobile.nativebinding.fixture.jni

// A JNI library's Java side, for NativeBindingCoverageTest: native code reads the field by name.
class FakeHubPointer(@JvmField val pointer: Long)
