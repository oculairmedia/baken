package com.letta.mobile.nativebinding

import com.letta.mobile.nativebinding.fixture.firstparty.CallsLibraryReturningStray
import com.letta.mobile.nativebinding.fixture.firstparty.OwnDllApi
import com.letta.mobile.nativebinding.fixture.firstparty.OwnDllTakingStray
import com.letta.mobile.nativebinding.fixture.firstparty.UsesStray
import com.letta.mobile.nativebinding.fixture.jni.FakeHubPointer
import com.letta.mobile.nativebinding.fixture.stray.DescriptorOnlyStruct
import com.letta.mobile.nativebinding.fixture.stray.MemberDescriptorOnlyStruct
import com.letta.mobile.nativebinding.fixture.stray.StrayStruct
import com.letta.mobile.nativebinding.fixture.uniffi.FakeConverter
import com.letta.mobile.nativebinding.fixture.uniffi.FakeDirectLib
import com.letta.mobile.nativebinding.fixture.uniffi.FakeFutureComplete
import com.letta.mobile.nativebinding.fixture.uniffi.FakeFutureCompleteImpl
import com.letta.mobile.nativebinding.fixture.uniffi.FakeHandle
import com.letta.mobile.nativebinding.fixture.uniffi.FakeLib
import com.letta.mobile.nativebinding.fixture.uniffi.FakeRustBuffer
import com.sun.jna.Structure
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The coverage contract: every class a binding exposes to native code is registered for the native
 * image and kept by R8, found from the compiled classes rather than listed, and first-party use of
 * an undeclared JNA type fails the build.
 */
class NativeBindingCoverageTest {
    private val fixture = "com.letta.mobile.nativebinding.fixture"

    private val uniffi = NativeBinding(
        name = "fake-uniffi",
        why = "test",
        kind = BindingKind.JNA,
        packages = listOf("$fixture.uniffi"),
    )
    private val jni = NativeBinding(name = "fake-jni", why = "test", kind = BindingKind.JNI, packages = listOf("$fixture.jni"))
    private val surface = BindingSurface(firstPartyPackages = listOf("$fixture.firstparty"), bindings = listOf(uniffi, jni))

    private val classpath: List<File> = listOf(FakeRustBuffer::class.java, Structure::class.java)
        .map { File(it.protectionDomain.codeSource.location.toURI()) }
        .distinct()
    private val index = ClassIndex.scan(classpath, surface::isFirstParty)

    private fun ReachabilityMetadata.Result.entry(cls: Class<*>): ReflectionEntry? =
        reflection.firstOrNull { !it.proxy && it.type == cls.name }

    private fun ReachabilityMetadata.Result.hasProxy(cls: Class<*>): Boolean =
        reflection.any { it.proxy && it.type == cls.name }

    @Test
    fun `a by-value Structure is registered by its type, whatever its name`() {
        val result = ReachabilityMetadata.compute(index, surface)
        for (cls in listOf(FakeRustBuffer::class.java, FakeRustBuffer.UniffiByValue::class.java)) {
            val entry = assertNotNull(result.entry(cls), "${cls.name} must be registered")
            assertTrue(entry.allPublicFields)
            assertTrue(entry.allDeclaredConstructors)
            assertTrue(entry.jniAccessible)
            assertFalse("condition" in entry.toJson(), "a callback argument is never reached statically, so no typeReached condition")
        }
    }

    @Test
    fun `callbacks, libraries and directly mapped classes are registered`() {
        val result = ReachabilityMetadata.compute(index, surface)
        assertEquals(true, result.entry(FakeFutureComplete::class.java)?.allPublicMethods)
        assertTrue(result.hasProxy(FakeFutureComplete::class.java))
        assertEquals(true, result.entry(FakeFutureCompleteImpl::class.java)?.jniAccessible)
        assertTrue(result.hasProxy(FakeLib::class.java))
        assertEquals(true, result.entry(FakeDirectLib::class.java)?.allDeclaredMethods)
        assertNull(result.entry(FakeConverter::class.java), "ordinary binding code is left to static analysis")
    }

    @Test
    fun `a NativeMapped handle is registered with its no-argument constructor`() {
        val entry = assertNotNull(ReachabilityMetadata.compute(index, surface).entry(FakeHandle::class.java))
        assertTrue(entry.allPublicConstructors)
        assertTrue(entry.allDeclaredConstructors)
        assertTrue(R8KeepRules.keeps(FakeHandle::class.java.name, index.jnaSupertypesOf(FakeHandle::class.java.name, surface), surface))
        assertTrue("-keepclassmembers class * implements com.sun.jna.NativeMapped {" in R8KeepRules.render(surface))
    }

    @Test
    fun `every class of a JNI binding is registered whole`() {
        val entry = assertNotNull(ReachabilityMetadata.compute(index, surface).entry(FakeHubPointer::class.java))
        assertTrue(entry.jniAccessible)
        assertTrue(entry.allDeclaredFields)
        assertTrue(entry.unsafeAllocated)
    }

    @Test
    fun `first-party JNA types are registered without being declared`() {
        assertTrue(ReachabilityMetadata.compute(index, surface).hasProxy(OwnDllApi::class.java))
    }

    @Test
    fun `first-party use of an undeclared JNA type is reported`() {
        val uncovered = ReachabilityMetadata.compute(index, surface).uncovered
        assertEquals(
            listOf(
                ReachabilityMetadata.Uncovered(OwnDllTakingStray::class.java.name, DescriptorOnlyStruct::class.java.name),
                ReachabilityMetadata.Uncovered(CallsLibraryReturningStray::class.java.name, MemberDescriptorOnlyStruct::class.java.name),
                ReachabilityMetadata.Uncovered(UsesStray::class.java.name, StrayStruct::class.java.name),
            ),
            uncovered,
            "a type named only in a method descriptor (declared or invoked) counts as used",
        )

        val declared = BindingSurface(
            firstPartyPackages = surface.firstPartyPackages,
            bindings = surface.bindings + NativeBinding(name = "stray", why = "test", kind = BindingKind.JNA, packages = listOf("$fixture.stray")),
        )
        assertEquals(emptyList(), ReachabilityMetadata.compute(index, declared).uncovered)
    }

    @Test
    fun `R8 keeps every class the native image registers for an Android binding`() {
        val result = ReachabilityMetadata.compute(index, surface)
        val registered = result.reflection.map { it.type }
        assertTrue(registered.isNotEmpty())
        for (name in registered) {
            assertTrue(R8KeepRules.keeps(name, index.jnaSupertypesOf(name, surface), surface), "R8 does not keep $name")
        }
        val rules = R8KeepRules.render(surface)
        assertTrue("-keep class $fixture.uniffi.** { *; }" in rules)
        assertTrue("-keep class $fixture.jni.** { *; }" in rules)
    }

    @Test
    fun `entries serialize to the reachability-metadata format`() {
        assertEquals(
            "{ \"type\": \"a.B\$C\", \"jniAccessible\": true, \"allDeclaredMethods\": true }",
            ReflectionEntry(type = "a.B\$C", jniAccessible = true, allDeclaredMethods = true).toJson(),
        )
        assertEquals("{ \"type\": { \"proxy\": [\"a.Lib\"] } }", ReflectionEntry(type = "a.Lib", proxy = true).toJson())
    }

    @Test
    fun `a binding without subpackages covers only its own package`() {
        val runtime = NativeBinding(name = "rt", why = "test", kind = BindingKind.JNI, packages = listOf("com.sun.jna"), subpackages = false)
        assertTrue(runtime.covers("com.sun.jna.Native"))
        assertTrue(runtime.covers("com.sun.jna.Structure\$ByValue"))
        assertFalse(runtime.covers("com.sun.jna.platform.win32.User32"))
        val rules = R8KeepRules.render(BindingSurface(firstPartyPackages = emptyList(), bindings = listOf(runtime)))
        assertTrue("-keep class com.sun.jna.* { *; }" in rules)
        assertFalse("com.sun.jna.**" in rules)
    }

    @Test
    fun `a desktop-only binding stays out of the Android rules`() {
        val desktopOnly = BindingSurface(
            firstPartyPackages = emptyList(),
            bindings = listOf(NativeBinding(name = "dll", why = "test", kind = BindingKind.JNA, classes = listOf("a.b.Dll"), targets = setOf(NativeTarget.DESKTOP))),
        )
        assertFalse("a.b.Dll" in R8KeepRules.render(desktopOnly))
        assertFalse(R8KeepRules.keeps("a.b.Dll", emptySet(), desktopOnly))
    }
}
