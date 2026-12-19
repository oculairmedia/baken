package ca.oculair.baken.runtime.iroh

import ca.oculair.baken.util.attr
import android.content.Context
import ca.oculair.baken.util.Telemetry

/** Installs the physical Android context before native Iroh operations. */
object IrohAndroidInit {
    fun install(context: Context) {
        runCatching {
            computer.iroh.IrohAndroid.installAndroidContext(context)
        }.onFailure { t: Throwable ->
            Telemetry.event("Iroh", "android_init.failed", "error" attr (t.message ?: t::class.simpleName.orEmpty()))
        }.onSuccess {
            Telemetry.event("Iroh", "android_init.ok")
        }
    }
}
