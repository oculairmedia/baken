package com.letta.mobile.desktop.touch

import com.letta.mobile.desktop.DesktopCrashReporter
import com.sun.jna.FunctionMapper
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.platform.win32.COM.COMUtils
import com.sun.jna.platform.win32.COM.Unknown
import com.sun.jna.platform.win32.Guid
import com.sun.jna.platform.win32.Ole32
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.ptr.ByteByReference
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import dev.nucleusframework.core.runtime.ExecutableRuntime
import dev.nucleusframework.core.runtime.Platform
import java.awt.Toolkit
import java.util.concurrent.atomic.AtomicBoolean

/** Show/hide the platform touch keyboard. Swapped for a fake in tests. */
internal interface DesktopTouchKeyboardController {
    fun show()
    fun hide()
}

/**
 * Reflectively binds the JDK's own private touch-keyboard natives on
 * `sun.awt.windows.WToolkit`: `showTouchKeyboard(boolean)` and
 * `hideTouchKeyboard()`.
 *
 * Measured directly on Windows 11 touch hardware: calling these two natives —
 * reflectively, from the EDT, with a normal focused window — raises and
 * dismisses the real touch keyboard. This is what the JDK itself calls from
 * `WToolkit.showOrHideTouchKeyboard`, which never fires for Compose because
 * that method only triggers for a focused `java.awt.TextComponent` /
 * `javax.swing.text.JTextComponent`, and Compose paints its text fields into a
 * Skia canvas — the focused AWT component is always the Compose panel. Calling
 * the private natives directly sidesteps that focused-component gate entirely.
 *
 * Needs `--add-opens java.desktop/sun.awt.windows=ALL-UNNAMED`. Without it,
 * [bindOrNull] returns null and the JVM build has only the InputPane route.
 */
internal object DesktopJdkTouchKeyboardAccessor {

    /**
     * Binds against [toolkit] — defaults to the live AWT toolkit
     * (`sun.awt.windows.WToolkit` on Windows) — or returns null when the
     * methods cannot be found (no `--add-opens`, non-Windows JDK build, a
     * future JDK that renames or drops them).
     *
     * [toolkit] is a parameter purely so a test can bind against a stand-in
     * object exposing matching method signatures and prove the invoke wrapper
     * never propagates a failure, without touching the real AWT toolkit or
     * popping a real keyboard on a CI box.
     */
    @Suppress("NoAnyType") // Bound by reflection; the stand-in cannot share a type with WToolkit.
    fun bindOrNull(toolkit: Any = Toolkit.getDefaultToolkit()): DesktopTouchKeyboardController? = runCatching {
        val showMethod = toolkit.javaClass
            .getDeclaredMethod("showTouchKeyboard", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }
        val hideMethod = toolkit.javaClass
            .getDeclaredMethod("hideTouchKeyboard")
            .apply { isAccessible = true }

        object : DesktopTouchKeyboardController {
            override fun show() {
                // A per-call throw must never escape into AWT's dispatch loop.
                runCatching { showMethod.invoke(toolkit, true) }
            }

            override fun hide() {
                runCatching { hideMethod.invoke(toolkit) }
            }
        }
    }.getOrNull()
}

/**
 * Raises and dismisses the Windows touch keyboard for Compose text fields.
 *
 * The primary route is the supported one for desktop apps: the WinRT `InputPane` of our foreground
 * window, reached through `IInputPaneInterop::GetForWindow` ([DesktopWindowsInputPane]). It needs no
 * AWT window and no JetBrains Runtime internals, so it works in the JVM build and in the GraalVM
 * native image alike, and with Nucleus' Tao windows.
 *
 * When the pane does not answer (an older Windows without the interop, or `TryShow` declining), the
 * JVM build falls back to [DesktopJdkTouchKeyboardAccessor], the JDK's private WToolkit natives. A
 * native image has no WToolkit to reflect on, so there the pane is the only route.
 *
 * The COM `ITipInvocation` / `TabTip.exe` route this replaced is gone: on measured Windows 11
 * hardware `CLSID_UIHostNoLaunch` is not registered (`REGDB_E_CLASSNOTREG`), relaunching TabTip is a
 * silent no-op while it runs, and the keyboard lives in `TextInputHost.exe`, so the legacy
 * `IPTip_Main_Window` visibility check is a proven false negative.
 */
internal object DesktopWindowsTouchKeyboard : DesktopTouchKeyboardController {
    private val failureLogged = AtomicBoolean(false)

    /** The JDK route, bound once, on a JVM only; null when its natives are not reachable. */
    private val jdkController: DesktopTouchKeyboardController? by lazy {
        if (ExecutableRuntime.isGraalVmNativeImage) null else DesktopJdkTouchKeyboardAccessor.bindOrNull()
    }

    override fun show() = route(DesktopWindowsInputPane::show, DesktopTouchKeyboardController::show)

    override fun hide() = route(DesktopWindowsInputPane::hide, DesktopTouchKeyboardController::hide)

    private fun route(pane: () -> Boolean, jdk: (DesktopTouchKeyboardController) -> Unit) {
        if (Platform.Current != Platform.Windows) return
        // Never fatal: the app is fully usable with a hardware keyboard.
        val answered = runCatching(pane).onFailure { error ->
            if (failureLogged.compareAndSet(false, true)) DesktopCrashReporter.logCrash(error, context = "windows touch keyboard")
        }.getOrDefault(false)
        if (!answered) jdkController?.let(jdk)
    }
}

/**
 * The WinRT `Windows.UI.ViewManagement.InputPane` for this process's foreground window, called by
 * vtable slot over JNA's COM support (there is no maintained WinRT projection for the JVM). Each
 * call runs on the caller's thread, the UI thread that owns the window, as the pane requires.
 */
internal object DesktopWindowsInputPane {
    private const val CLASS_ID = "Windows.UI.ViewManagement.InputPane"
    private val IID_INPUT_PANE_INTEROP = Guid.IID("75CF2C57-9195-4931-8332-F0B409E916AF")
    private val IID_INPUT_PANE2 = Guid.IID("8A6B3F26-7090-4793-944C-C3F2CDE26276")

    /** Slots after IUnknown's three and IInspectable's three. */
    private const val GET_FOR_WINDOW = 6
    private const val TRY_SHOW = 6
    private const val TRY_HIDE = 7

    /** True when the pane agreed to show; false when there is no pane for our window or it declined. */
    fun show(): Boolean = callPane(TRY_SHOW)

    /** True when the pane agreed to hide. */
    fun hide(): Boolean = callPane(TRY_HIDE)

    private fun callPane(slot: Int): Boolean {
        val hwnd = ownForegroundWindow() ?: return false
        // S_FALSE / RPC_E_CHANGED_MODE mean the thread already has an apartment, which is all we need.
        Ole32.INSTANCE.CoInitializeEx(null, Ole32.COINIT_APARTMENTTHREADED)
        val interop = activationFactory() ?: return false
        try {
            val out = PointerByReference()
            val found = COMUtils.SUCCEEDED(interop.getForWindow(GET_FOR_WINDOW, hwnd, IID_INPUT_PANE2, out))
            val pane = out.value?.takeIf { found } ?: return false
            val inputPane = WinRtObject(pane)
            try {
                val result = ByteByReference()
                return COMUtils.SUCCEEDED(inputPane.callWithByteResult(slot, result)) && result.value.toInt() != 0
            } finally {
                inputPane.Release()
            }
        } finally {
            interop.Release()
        }
    }

    private fun activationFactory(): WinRtObject? {
        val name = PointerByReference()
        if (!COMUtils.SUCCEEDED(Combase.INSTANCE.windowsCreateString(WString(CLASS_ID), CLASS_ID.length, name))) return null
        try {
            val factory = PointerByReference()
            val hr = Combase.INSTANCE.roGetActivationFactory(name.value, IID_INPUT_PANE_INTEROP, factory)
            return factory.value?.takeIf { COMUtils.SUCCEEDED(hr) }?.let(::WinRtObject)
        } finally {
            Combase.INSTANCE.windowsDeleteString(name.value)
        }
    }

    private fun ownForegroundWindow(): WinDef.HWND? {
        val hwnd = User32.INSTANCE.GetForegroundWindow() ?: return null
        val pid = IntByReference()
        User32.INSTANCE.GetWindowThreadProcessId(hwnd, pid)
        return hwnd.takeIf { pid.value.toLong() == ProcessHandle.current().pid() }
    }

    /** A WinRT object called by vtable slot, the object itself passed first. */
    private class WinRtObject(pointer: Pointer) : Unknown(pointer) {
        /** IInputPaneInterop::GetForWindow: the pane for [hwnd] as [iid], written to [pane]. */
        fun getForWindow(slot: Int, hwnd: WinDef.HWND, iid: Guid.IID, pane: PointerByReference): Int =
            _invokeNativeInt(slot, arrayOf(this.pointer, hwnd, iid, pane))

        /** A method whose only argument is a one-byte out value (IInputPane2::TryShow/TryHide). */
        fun callWithByteResult(slot: Int, result: ByteByReference): Int = _invokeNativeInt(slot, arrayOf(this.pointer, result))
    }
}

/** The WinRT string and activation entry points in combase.dll, exported in PascalCase. */
internal interface Combase : Library {
    fun windowsCreateString(source: WString, length: Int, string: PointerByReference): Int

    fun windowsDeleteString(string: Pointer?): Int

    fun roGetActivationFactory(activatableClassId: Pointer?, iid: Guid.GUID, factory: PointerByReference): Int

    companion object {
        val INSTANCE: Combase by lazy {
            val exports = FunctionMapper { _, method -> method.name.replaceFirstChar(Char::uppercaseChar) }
            Native.load("combase", Combase::class.java, mapOf(Library.OPTION_FUNCTION_MAPPER to exports))
        }
    }
}

/**
 * Decides whether a Compose text-input session should raise the touch keyboard,
 * and pairs each show with exactly one hide.
 *
 * Split out from the Compose interceptor so the "only for touch" rule is unit
 * testable: mouse and precision-touchpad users must never see TabTip, and text
 * fields are also focused programmatically (the chat composer autofocuses) and
 * by Tab, neither of which should summon a keyboard.
 */
internal class DesktopTouchKeyboardSessionGate(
    private val controller: DesktopTouchKeyboardController,
    private val origin: DesktopTouchOriginTracker,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private var active = false
    private var raised = false

    /** Returns true when the keyboard was raised; pass that back to [end]. */
    fun begin(): Boolean {
        active = true
        val raise = origin.wasTouch(nowMillis())
        if (raise) {
            controller.show()
            raised = true
        }
        return raised
    }

    /**
     * A finger landed on a text field that is already in a session.
     *
     * [begin] only runs when the session starts, so a tap on a composer that
     * already has focus would otherwise never call [DesktopTouchKeyboardController.show].
     */
    fun fingerTapped() {
        if (!active || raised) return
        controller.show()
        raised = true
    }

    fun end(raised: Boolean) {
        active = false
        if (raised || this.raised) controller.hide()
        this.raised = false
    }
}

/** The live text-input gate, so the touch shim can raise the keyboard on a later tap. */
internal object DesktopTouchKeyboardTaps {
    @Volatile
    var gate: DesktopTouchKeyboardSessionGate? = null
}
