package ca.oculair.baken.runtime.local

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.Log
import ca.oculair.meridian.BuildConfig
import ca.oculair.baken.util.flight.RotatingLineFile
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The on-device runtime's lifecycle, kept past logcat (letta-mobile-by4vm.121.11): every line the
 * [ca.oculair.baken.data.runtime.host.LocalAppServerHost] logs (`[lifecycle]` launch, readiness and
 * exit lines, node's stdout and stderr) plus the launch source's own timings goes to logcat at INFO
 * under [TAG] and to [RotatingLineFile] `files/embedded-lettacode/runtime-lifecycle.log`. The node
 * runs once per app process, so its first failure must survive the log buffer rotating.
 *
 * Read it with `adb shell run-as <package> cat files/embedded-lettacode/runtime-lifecycle.log`, or
 * Settings > Developer > Copy runtime log on a debug build.
 */
@Singleton
class RuntimeLifecycleLog internal constructor(private val file: RotatingLineFile) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(RotatingLineFile(runtimeLifecycleLogFile(context)))

    fun line(message: String) {
        Log.i(TAG, message)
        file.append("${Instant.now()} $message")
    }

    /** Everything kept, oldest first. */
    fun read(): String = file.read()

    companion object {
        const val TAG = "LocalAppServer"
    }
}

/** Where [RuntimeLifecycleLog] keeps its lines. */
fun runtimeLifecycleLogFile(context: Context): File =
    File(File(context.filesDir, "embedded-lettacode"), "runtime-lifecycle.log")

/** Copies the on-device debug log only on an explicit Settings action. */
internal fun copyRuntimeLifecycleLog(context: Context): String {
    val text = RuntimeLifecycleLog(context).read()
    if (text.isBlank()) return "The runtime log is empty"
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return "No clipboard"
    clipboard.setPrimaryClip(ClipData.newPlainText("letta runtime log", text))
    return "Runtime log copied"
}

/** The file in `files/embedded-lettacode/` whose presence turns the runtime's compat trace on (debug builds only). */
const val COMPAT_TRACE_SWITCH = "compat-trace"

/**
 * letta-mobile-by4vm.110.7.2: `LETTA_COMPAT_TRACE=1` makes node18-compat.cjs log each shim it uses
 * (`[node18-compat] hit <name>`) to the runtime log, which is how the W7 compat-trace item learns what a
 * device run needed. A debug build turns it on when [COMPAT_TRACE_SWITCH] exists in [baseDirectory]
 * (`adb shell run-as <pkg> touch files/embedded-lettacode/compat-trace`; delete it to turn it off); the next
 * launch reads it. Any other build never reads the file, so there is no way to switch it on.
 */
fun compatTraceEnvironment(baseDirectory: File?, debug: Boolean = BuildConfig.DEBUG): Map<String, String> =
    if (debug && File(baseDirectory, COMPAT_TRACE_SWITCH).exists()) mapOf("LETTA_COMPAT_TRACE" to "1") else emptyMap()
