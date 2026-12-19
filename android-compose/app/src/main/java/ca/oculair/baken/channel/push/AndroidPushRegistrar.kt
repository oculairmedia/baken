package ca.oculair.baken.channel.push

import ca.oculair.baken.data.push.PushInstance
import android.content.Context
import android.os.Build
import android.content.pm.PackageManager
import ca.oculair.baken.data.model.DisplayNames
import ca.oculair.baken.data.push.PushDistributorInfo
import ca.oculair.baken.data.push.PushTransportRegistrar
import ca.oculair.baken.data.push.wire.WebPushSubscriptionRequest
import dagger.hilt.android.qualifiers.ApplicationContext
import org.unifiedpush.android.connector.UnifiedPush
import org.unifiedpush.android.connector.data.ResolvedDistributor
import org.unifiedpush.android.connector.data.PushEndpoint
import javax.inject.Inject

class AndroidPushRegistrar @Inject constructor(
    @ApplicationContext private val context: Context,
) : PushTransportRegistrar {
    override fun availableDistributors(): List<PushDistributorInfo> =
        UnifiedPush.getDistributors(context).map { id ->
            val embedded = id == context.packageName
            PushDistributorInfo(id, if (embedded) "Embedded FCM" else applicationLabel(id), embedded)
        }

    override fun defaultDistributorId(): String? = when (val result = UnifiedPush.resolveDefaultDistributor(context)) {
        is ResolvedDistributor.Found -> result.packageName
        else -> UnifiedPush.getSavedDistributor(context)
    }

    override fun register(distributor: PushDistributorInfo, vapidPublicKey: String, instance: PushInstance) {
        UnifiedPush.saveDistributor(context, distributor.id)
        UnifiedPush.register(context, instance = instance.value, messageForDistributor = DisplayNames.PRODUCT, vapid = vapidPublicKey)
    }

    override fun unregister(instance: PushInstance) = UnifiedPush.unregister(context, instance.value)

    internal fun subscription(endpoint: PushEndpoint): WebPushSubscriptionRequest? {
        val keys = endpoint.pubKeySet ?: return null
        val url = endpoint.url.takeUnless(String::isBlank) ?: return null
        val publicKey = keys.pubKey.takeUnless(String::isBlank) ?: return null
        return keys.auth.takeUnless(String::isBlank)?.let { WebPushSubscriptionRequest(url, publicKey, it, Build.MODEL) }
    }

    @Suppress("DEPRECATION")
    private fun applicationLabel(packageId: String): String = try {
        val manager = context.packageManager
        manager.getApplicationLabel(manager.getApplicationInfo(packageId, 0)).toString()
    } catch (_: PackageManager.NameNotFoundException) {
        packageId
    }
}
