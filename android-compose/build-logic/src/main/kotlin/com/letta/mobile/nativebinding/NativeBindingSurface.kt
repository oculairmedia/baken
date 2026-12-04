package com.letta.mobile.nativebinding

/**
 * The one declaration of the app's native-binding surface: every package and class that native code
 * reaches by name, through JNA or JNI. Android's R8 keep rules ([R8KeepRules]) and the desktop
 * GraalVM native image's reachability metadata ([ReachabilityMetadata]) are both generated from it,
 * so a binding added here is covered on every target, and a new UniFFI struct inside a declared
 * package is covered with no edit at all.
 *
 * R8 and native-image fail the same way when this is wrong: the build succeeds, debug and JVM runs
 * work, and the release or native binary dies the first time it crosses the binding. Both targets
 * have shipped that crash, so an entry here is never removed without the probe suite passing on
 * both.
 */
object NativeBindingSurface : BindingSurface(
    /*
     * First-party code. Every JNA subtype in it (a Library interface for a system DLL, a Structure
     * for a Win32 call) is registered for the native image without being listed, and every JNA type
     * it uses from a library must be covered by a binding below.
     */
    firstPartyPackages = listOf("com.letta.mobile"),
    bindings = listOf(
        NativeBinding(
            name = "jna",
            why = "JNA's native initIDs() looks up Pointer.peer and Structure fields by name. " +
                "Renamed by R8, class-init of every JNA binding fails (production v0.16.0, Iroh).",
            kind = BindingKind.JNA,
            packages = listOf("com.sun.jna"),
            targets = setOf(NativeTarget.ANDROID),
        ),
        NativeBinding(
            name = "jna-runtime",
            why = "JNA's dispatch library reaches its own runtime classes over JNI (Native, Pointer, " +
                "Structure, CallbackReference, the ptr and win32 helpers). The JNA jar ships no " +
                "native-image metadata for them. jna-platform's packages are not included: only " +
                "what the app uses from them is declared below.",
            kind = BindingKind.JNI,
            packages = listOf("com.sun.jna", "com.sun.jna.ptr", "com.sun.jna.win32", "com.sun.jna.internal"),
            subpackages = false,
            targets = setOf(NativeTarget.DESKTOP),
        ),
        NativeBinding(
            name = "iroh",
            why = "UniFFI binding for Iroh (libiroh_ffi): RustBuffer, RustCallStatus, callback " +
                "vtables and their by-value forms are JNA Structures written by field name.",
            kind = BindingKind.JNA,
            packages = listOf("computer.iroh"),
        ),
        NativeBinding(
            name = "baken-core",
            why = "UniFFI binding for the Rust core (libbaken_core): JNA Structures written by " +
                "field name and native methods registered by name.",
            kind = BindingKind.JNA,
            packages = listOf("com.letta.mobile.core.ffi"),
        ),
        NativeBinding(
            name = "automerge",
            why = "Automerge JNI resolves repository pointers, result variants and callbacks by " +
                "Java name; its native libraries come with no keep rules or native-image metadata.",
            kind = BindingKind.JNI,
            packages = listOf("org.automerge"),
        ),
        NativeBinding(
            name = "windows-dpapi",
            why = "The desktop secret vault seals secrets with DPAPI through jna-platform: a proxy " +
                "for Crypt32 and Kernel32 (Crypt32Util frees the blob through it) and field " +
                "access for DATA_BLOB.",
            kind = BindingKind.JNA,
            classes = listOf(
                "com.sun.jna.platform.win32.Crypt32",
                "com.sun.jna.platform.win32.Kernel32",
                "com.sun.jna.platform.win32.WinCrypt",
            ),
            targets = setOf(NativeTarget.DESKTOP),
        ),
        NativeBinding(
            name = "windows-shell",
            why = "The Windows touch keyboard creates its COM object through Ole32 with Guid " +
                "Structures, and the touch keyboard, the quick query and the window chrome call " +
                "User32 and dwmapi with window handles. JNA creates the handle, message parameter, " +
                "HRESULT and COM pointer values it returns through their no-argument constructors.",
            kind = BindingKind.JNA,
            classes = listOf(
                "com.sun.jna.platform.win32.Guid",
                "com.sun.jna.platform.win32.Ole32",
                "com.sun.jna.platform.win32.User32",
                "com.sun.jna.platform.win32.WinDef\$HWND",
                "com.sun.jna.platform.win32.WinDef\$LPARAM",
                "com.sun.jna.platform.win32.WinDef\$WPARAM",
                "com.sun.jna.platform.win32.WinNT\$HRESULT",
                "com.sun.jna.platform.win32.COM.Unknown",
            ),
            targets = setOf(NativeTarget.DESKTOP),
        ),
    ),
) {
    const val JNA_STRUCTURE = "com.sun.jna.Structure"
    const val JNA_CALLBACK = "com.sun.jna.Callback"
    const val JNA_LIBRARY = "com.sun.jna.Library"

    /** JNA converts these (HWND, DWORD, ...) by creating them through their no-argument constructor. */
    const val JNA_NATIVE_MAPPED = "com.sun.jna.NativeMapped"
}

/** A native-binding surface; [NativeBindingSurface] is the app's, tests declare their own. */
open class BindingSurface(
    val firstPartyPackages: List<String>,
    val bindings: List<NativeBinding>,
) {
    /** The JNA supertypes whose subtypes native code reads by name, wherever they are declared. */
    val jnaSupertypes: List<String> = listOf(
        NativeBindingSurface.JNA_STRUCTURE,
        NativeBindingSurface.JNA_CALLBACK,
        NativeBindingSurface.JNA_LIBRARY,
        NativeBindingSurface.JNA_NATIVE_MAPPED,
    )

    fun bindingsFor(target: NativeTarget): List<NativeBinding> = bindings.filter { target in it.targets }

    fun isFirstParty(className: String): Boolean = firstPartyPackages.any { className.isInPackage(it) }

    /** A stable fingerprint for task inputs. */
    fun fingerprint(): String = (bindings.map { it.toString() } + jnaSupertypes + firstPartyPackages).joinToString("\n")
}

/** Where a binding runs: the minified Android build or the desktop native image. */
enum class NativeTarget { ANDROID, DESKTOP }

enum class BindingKind {
    /**
     * Reached through JNA: Structures, Callbacks, Library interfaces and classes with native
     * methods are registered; everything else in the package is ordinary code.
     */
    JNA,

    /** Reached through JNI from native code: every class is kept and registered whole. */
    JNI,
}

/**
 * A package tree or a set of classes that native code reaches by name.
 *
 * [packages] cover their whole tree (`computer.iroh` covers `computer.iroh.internal`), or only their
 * own classes when [subpackages] is false. [classes] cover the class and its nested classes
 * (`WinCrypt` covers `WinCrypt$DATA_BLOB`).
 */
data class NativeBinding(
    val name: String,
    val why: String,
    val kind: BindingKind,
    val packages: List<String> = emptyList(),
    val classes: List<String> = emptyList(),
    val subpackages: Boolean = true,
    val targets: Set<NativeTarget> = NativeTarget.entries.toSet(),
) {
    init {
        require(packages.isNotEmpty() || classes.isNotEmpty()) { "Binding $name covers nothing" }
    }

    /** Whether [className] (binary name, `a.b.C$D`) lies in this binding. */
    fun covers(className: String): Boolean =
        packages.any { if (subpackages) className.isInPackage(it) else className.packageName() == it } ||
            classes.any { className == it || className.startsWith("$it$") }
}

internal fun String.isInPackage(packageName: String): Boolean = startsWith("$packageName.")

/** The package of a binary class name (`a.b.C$D` is in `a.b`). */
internal fun String.packageName(): String = substringBeforeLast('.', "")
