package com.letta.mobile.debug

import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import ca.oculair.meridian.BuildConfig
import com.letta.mobile.core.ffi.NodeClass
import com.letta.mobile.data.node.core.AndroidCoreNodeDirs
import com.letta.mobile.data.node.core.CoreNodeSlice
import com.letta.mobile.data.node.core.CoreNodeSliceConfig
import com.letta.mobile.data.node.core.NoRuntimeHost
import com.letta.mobile.data.node.core.ProcessPlatformSignals
import com.letta.mobile.data.security.KeystoreIrohIdentityStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Debug-only probe of the Rust core on a phone: loads `libbaken_core.so` from the APK, starts a
 * core node with this device's identity, reads node.info and stops it, then shows node.info and
 * the step timings and logs them under the `BakenCoreSlice` tag. The probe observes the same process
 * lifecycle and default network as the phone node. Launch it with ADB:
 *
 *   adb shell am start -n com.letta.mobile.dev/com.letta.mobile.debug.BakenCoreSliceActivity
 *
 * Launched into a stopped app, the native load timing is a cold one.
 */
class BakenCoreSliceActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val output = TextView(this).apply { setTextIsSelectable(true) }
        setContentView(output)
        val keys = KeystoreIrohIdentityStore.forApp(applicationContext)
        val slice = CoreNodeSlice(keys, NoRuntimeHost(), ProcessPlatformSignals.of(applicationContext), SystemClock::elapsedRealtime)
        val config = CoreNodeSliceConfig(AndroidCoreNodeDirs.slice(this), NodeClass.PHONE, BuildConfig.VERSION_NAME, WORKER_THREADS)
        lifecycleScope.launch {
            val lines = try {
                val report = slice.run(config, this)
                listOf(report.infoLine(), report.timings.line())
            } catch (e: CancellationException) {
                throw e
            } catch (e: UnsatisfiedLinkError) {
                Log.e(TAG, "libbaken_core.so is not in this APK", e)
                listOf("failed: $e")
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                Log.e(TAG, "core slice failed", e)
                listOf("failed: $e")
            }
            lines.forEach { Log.i(TAG, it) }
            output.text = lines.joinToString("\n\n")
        }
    }

    private companion object {
        const val TAG = "BakenCoreSlice"
        const val WORKER_THREADS = 2u
    }
}
