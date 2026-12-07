package com.letta.mobile.probes

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.util.Base64
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.letta.mobile.data.smoke.BindingProbes
import com.letta.mobile.data.smoke.NativeProbeRun
import com.letta.mobile.data.smoke.NativeProbeSet
import com.letta.mobile.data.transport.iroh.readiness.IrohReadinessProbe
import java.io.File
import java.util.UUID
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext

/**
 * Runs the native probes inside the minified benchmark build, which R8 shrinks with the release rules,
 * so a keep rule that went missing fails CI instead of a production release (as Iroh did in v0.16.0):
 * the shared [BindingProbes] (UniFFI callback structs, an Automerge notebook), Iroh readiness, and
 * Android's own clipboard and secret store. CI starts this activity, waits for `done` under [TAG] in
 * logcat and fails on any `fail` line (scripts/android/release-probes.sh).
 *
 * Only the clipboard probe needs window focus. Each result is logged at warning level because
 * the release rules strip Log.v/d/i.
 */
class NativeProbeActivity : ComponentActivity() {
    private val focused = MutableStateFlow(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.w(TAG, "begin")
        lifecycleScope.launch {
            val platform = AndroidPlatformProbes(applicationContext) {
                withTimeout(30.seconds) { focused.first { it } }
            }
            NativeProbeRun.runAll(listOf(platform, BindingProbes), mapOf("iroh-ready" to suspend { irohReady() })) { line ->
                ensureActive()
                Log.w(TAG, line)
            }
            finish()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        focused.value = hasFocus
    }

    /** Binds a relay-free endpoint and waits for its first native-to-Kotlin callback. */
    private suspend fun irohReady(): String = withContext(Dispatchers.IO) {
        val marker = File(cacheDir, "native-probes/iroh-ready.txt")
        try {
            IrohReadinessProbe.report(marker, timeout = 60.seconds)
            val outcome = marker.readText().trim()
            check(outcome.startsWith("ready ")) { outcome }
            outcome
        } finally {
            marker.delete()
        }
    }

    private companion object {
        const val TAG = "NativeProbe"
    }
}

/**
 * Android's clipboard (as text fields copy and paste) and its secret store (encrypted shared
 * preferences under the app's master key, as EncryptedPrefsHelper saves secrets, in a file of the
 * probe's own that it deletes afterwards).
 */
private class AndroidPlatformProbes(
    private val context: Context,
    private val awaitClipboardFocus: suspend () -> Unit,
) : NativeProbeSet {
    private val clipboard = context.getSystemService(ClipboardManager::class.java)

    override fun probes(): Map<String, suspend () -> String> = mapOf(
        "clipboard-text" to suspend { clipboardRoundTrip() },
        "secret-vault" to suspend { withContext(Dispatchers.IO) { vaultRoundTrip() } },
    )

    private suspend fun clipboardRoundTrip(): String = withContext(Dispatchers.Main) {
        awaitClipboardFocus()
        val before = readText()
        val token = "letta-native-probe-${UUID.randomUUID()}"
        clipboard.setPrimaryClip(ClipData.newPlainText("native-probe", token))
        val after = readText()
        check(after == token) { "wrote $token, read back ${NativeProbeRun.digest(after)}" }
        "read ${NativeProbeRun.digest(before)} wrote $token"
    }

    private fun readText(): String? =
        clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()

    private fun vaultRoundTrip(): String {
        val masterKey = MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        val prefs = EncryptedSharedPreferences.create(
            context,
            PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
        try {
            val plaintext = "letta-vault-probe".encodeToByteArray()
            check(prefs.edit().putString(KEY, Base64.encodeToString(plaintext, Base64.NO_WRAP)).commit()) { "commit failed" }
            val restored = Base64.decode(checkNotNull(prefs.getString(KEY, null)) { "nothing read back" }, Base64.NO_WRAP)
            check(restored.contentEquals(plaintext)) { "the vault did not round-trip" }
            return "EncryptedSharedPreferences"
        } finally {
            context.deleteSharedPreferences(PREFS_NAME)
        }
    }

    private companion object {
        const val PREFS_NAME = "letta_native_probe"
        const val KEY = "probe"
    }
}
