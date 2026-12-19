package ca.oculair.baken.probes

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import ca.oculair.baken.data.node.core.CoreNodeActivation
import ca.oculair.baken.data.repository.api.FeatureFlag
import ca.oculair.baken.data.repository.api.ISettingsRepository
import ca.oculair.baken.data.session.ProcessScope
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Prepare the benchmark package before the measured process starts. No production receiver exists. */
@AndroidEntryPoint
class CoreBenchmarkReceiver : BroadcastReceiver() {
    @Inject lateinit var settings: ISettingsRepository
    @Inject lateinit var activation: CoreNodeActivation
    @Inject @field:ProcessScope lateinit var scope: CoroutineScope

    override fun onReceive(context: Context, intent: Intent) {
        if (!isOrderedBroadcast) return
        val requested = intent.getBooleanExtra("enabled", false).takeIf { intent.hasExtra("enabled") }
        val reply = goAsync()
        scope.launch {
            try {
                val flag = FeatureFlag.CORE_LIGHT_NODE
                val ready = withTimeoutOrNull(8.seconds) {
                    if (requested != null) {
                        settings.setFeatureFlag(flag, requested)
                        settings.getFeatureFlag(flag).first { it == requested }
                        // Fail an on run if the supplied APK cannot actually start the native node.
                        activation.node.first { (it != null) == requested }
                    }
                    settings.getFeatureFlag(flag).first()
                }
                reply.resultCode = when (ready) {
                    true -> ON
                    false -> OFF
                    null -> 0
                }
            } finally {
                reply.finish()
            }
        }
    }

    private companion object {
        const val OFF = 100
        const val ON = 101
    }
}
