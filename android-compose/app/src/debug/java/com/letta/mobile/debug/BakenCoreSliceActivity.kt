package com.letta.mobile.debug

import android.net.ConnectivityManager
import android.net.Network
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import ca.oculair.meridian.BuildConfig
import com.letta.mobile.core.ffi.NodeClass
import com.letta.mobile.data.node.core.AndroidCoreNodeDirs
import com.letta.mobile.data.node.core.CoreNodeSlice
import com.letta.mobile.data.node.core.CoreNodeSliceConfig
import com.letta.mobile.data.node.core.NoRuntimeHost
import com.letta.mobile.data.node.core.PlatformSignals
import com.letta.mobile.data.node.core.foregroundSignals
import com.letta.mobile.data.node.core.networkChangesAfterFirstReading
import com.letta.mobile.data.security.KeystoreIrohIdentityStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Debug-only probe of the Rust core on a phone: loads `libbaken_core.so` from the APK, starts a
 * core node with this device's identity, reads node.info and stops it, then shows node.info and
 * the step timings and logs them under the `BakenCoreSlice` tag. While it runs the node hears this
 * activity's foreground and the default network's changes. Nothing else in the app starts the
 * core; this runs only when launched by ADB:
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
        val slice = CoreNodeSlice(keys, NoRuntimeHost(), platformSignals(), SystemClock::elapsedRealtime)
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

    /**
     * This activity's started state and the default network's readings, through the shared rules
     * (ffi-v1 F-20a): foreground while started, and each change of the default network after its
     * first reading, appearing or going away included.
     */
    private fun platformSignals(): PlatformSignals = PlatformSignals(
        foreground = foregroundSignals(lifecycle.currentStateFlow.map { it.isAtLeast(Lifecycle.State.STARTED) }),
        networkChanges = networkChangesAfterFirstReading(defaultNetwork()),
    )

    /** The default network now and at each change; null while there is none. Without the service, nothing. */
    private fun defaultNetwork(): Flow<Network?> = callbackFlow {
        val connectivity = getSystemService(ConnectivityManager::class.java) ?: return@callbackFlow awaitClose()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                trySend(network)
            }

            override fun onLost(network: Network) {
                trySend(null)
            }
        }
        trySend(connectivity.activeNetwork)
        connectivity.registerDefaultNetworkCallback(callback)
        awaitClose { connectivity.unregisterNetworkCallback(callback) }
    }

    private companion object {
        const val TAG = "BakenCoreSlice"
        const val WORKER_THREADS = 2u
    }
}
