package com.letta.mobile.desktop.nativebinding

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Structure
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.lang.reflect.Modifier
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The native image's generated metadata covers every class the real bindings expose to native code.
 * It loads the binding classes themselves (the Iroh and Rust core UniFFI bindings, Automerge) and
 * checks each Structure, Callback, Library and JNI class against the metadata the build put on the
 * classpath, so a binding class that regeneration missed fails here before it crashes a native build.
 */
class NativeBindingMetadataTest {
    private val metadata: JsonObject by lazy {
        val text = javaClass.classLoader.getResource(RESOURCE)?.readText()
            ?: fail("$RESOURCE is not on the test classpath: the native-bindings plugin did not run")
        Json.parseToJsonElement(text).jsonObject
    }

    private val registered: Map<String, JsonObject> by lazy {
        metadata.getValue("reflection").jsonArray.mapNotNull { entry ->
            val record = entry.jsonObject
            (record["type"] as? JsonPrimitive)?.content?.let { it to record }
        }.toMap()
    }

    private val proxies: Set<String> by lazy {
        metadata.getValue("reflection").jsonArray
            .mapNotNull { (it.jsonObject["type"] as? JsonObject)?.get("proxy")?.jsonArray?.single()?.jsonPrimitive?.content }
            .toSet()
    }

    @Test
    fun everyIrohBindingClassNativeCodeReachesIsRegistered() = assertJnaBindingCovered("computer.iroh.Endpoint")

    @Test
    fun everyRustCoreBindingClassNativeCodeReachesIsRegistered() {
        val pkg = "com.letta.mobile.core.ffi"
        assertJnaBindingCovered("$pkg.RustBuffer")
        val classes = classesBeside("$pkg.RustBuffer", pkg)
        for (name in listOf("RustBuffer", "RustBuffer\$ByValue", "UniffiRustCallStatus")) {
            assertFlags("$pkg.$name", "jniAccessible", "allPublicFields", "allDeclaredFields", "allDeclaredConstructors")
        }
        for (trait in listOf("RuntimeHost", "PlatformHooks", "MembershipListener")) {
            val callbacks = classes.filter { it.simpleName.startsWith("UniffiCallbackInterface$trait") }
            assertTrue(callbacks.isNotEmpty(), "no JNA callbacks found for $trait")
            callbacks.forEach { assertFlags(it.name, "jniAccessible", "allPublicMethods") }
            assertFlags("$pkg.UniffiVTableCallbackInterface$trait", "jniAccessible", "allPublicFields")
        }
        for (name in listOf("IntegrityCheckingUniffiLib", "UniffiLib")) {
            assertFlags("$pkg.$name", "jniAccessible", "allDeclaredMethods")
        }
    }

    private fun assertFlags(name: String, vararg flags: String) {
        val registration = registered[name] ?: fail("$name is missing from native-image metadata")
        for (flag in flags) {
            assertTrue(registration[flag]?.jsonPrimitive?.boolean == true, "$name needs $flag")
        }
    }

    @Test
    fun everyAutomergeClassIsRegisteredForJni() {
        val classes = classesBeside("org.automerge.repo.Repo", "org.automerge")
        assertTrue(classes.isNotEmpty())
        val missing = classes.map { it.name }.filterNot { it in registered }
        assertTrue(missing.isEmpty(), "Automerge classes missing from the native-image metadata: $missing")
    }

    @Test
    fun firstPartyAndDpapiBindingsAreRegistered() {
        val expectedProxies = listOf(
            "com.sun.jna.platform.win32.Crypt32",
            "com.sun.jna.platform.win32.Kernel32",
            "com.letta.mobile.desktop.DesktopWindowsChrome\$DwmApi",
            "com.letta.mobile.desktop.avatar.rive.RiveBridgeNative",
        )
        assertTrue(proxies.containsAll(expectedProxies), "missing proxies: ${expectedProxies - proxies}")
        assertTrue("com.sun.jna.platform.win32.WinCrypt\$DATA_BLOB" in registered)
    }

    private fun assertJnaBindingCovered(anchor: String) {
        val pkg = anchor.substringBeforeLast('.')
        val classes = classesBeside(anchor, pkg)
        val reached = classes.filter { cls ->
            Structure::class.java.isAssignableFrom(cls) ||
                Callback::class.java.isAssignableFrom(cls) ||
                Library::class.java.isAssignableFrom(cls) ||
                cls.declaredMethods.any { Modifier.isNative(it.modifiers) }
        }
        assertTrue(reached.any { Structure::class.java.isAssignableFrom(it) }, "no Structures found in $pkg")
        val missing = reached.map { it.name }.filterNot { it in registered }
        assertTrue(missing.isEmpty(), "$pkg classes native code reaches but the native-image metadata misses: $missing")
        val missingProxies = reached
            .filter { it.isInterface && (Callback::class.java.isAssignableFrom(it) || Library::class.java.isAssignableFrom(it)) }
            .map { it.name }
            .filterNot { it in proxies }
        assertTrue(missingProxies.isEmpty(), "$pkg interfaces without a proxy registration: $missingProxies")
    }

    /** Every class in [pkg]'s tree that sits in the same jar or directory as [anchor]. */
    private fun classesBeside(anchor: String, pkg: String): List<Class<*>> {
        val loader = javaClass.classLoader
        val location = File(Class.forName(anchor, false, loader).protectionDomain.codeSource.location.toURI())
        val prefix = pkg.replace('.', '/') + "/"
        val paths = if (location.isDirectory) {
            location.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }
                .map { it.relativeTo(location).invariantSeparatorsPath }.toList()
        } else {
            ZipFile(location).use { zip -> zip.entries().asSequence().map { it.name }.toList() }
        }
        return paths
            .filter { it.startsWith(prefix) && it.endsWith(".class") && !it.endsWith("module-info.class") }
            .map { Class.forName(it.removeSuffix(".class").replace('/', '.'), false, loader) }
    }

    private companion object {
        const val RESOURCE = "META-INF/native-image/com.letta.mobile/desktop-native-bindings/reachability-metadata.json"
    }
}
