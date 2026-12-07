package com.letta.mobile.channel.push

import android.content.Context
import android.os.Build
import android.content.pm.PackageManager
import com.letta.mobile.data.model.DisplayNames
import com.letta.mobile.data.push.PushDistributorInfo
import com.letta.mobile.data.push.PushTransportRegistrar
import com.letta.mobile.data.push.wire.WebPushSubscriptionRequest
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

    override fun register(distributorId: String, vapidPublicKey: String, instance: String) {
        UnifiedPush.saveDistributor(context, distributorId)
        UnifiedPush.register(context, instance = instance, messageForDistributor = DisplayNames.PRODUCT, vapid = vapidPublicKey)
    }

    override fun unregister(instance: String) = UnifiedPush.unregister(context, instance)

    internal fun subscription(endpoint: PushEndpoint): WebPushSubscriptionRequest? {
        val keys = endpoint.pubKeySet ?: return null
        val url = endpoint.url.takeUnless(String::isBlank) ?: return null
        val publicKey = keys.pubKey.takeUnless(String::isBlank) ?: return null
        val auth = keys.auth.takeUnless(String::isBlank) ?: return null
        return WebPushSubscriptionRequest(url, publicKey, auth, Build.MODEL)
    }

    @Suppress("DEPRECATION")
    private fun applicationLabel(packageId: String): String = try {
        val manager = context.packageManager
        manager.getApplicationLabel(manager.getApplicationInfo(packageId, 0)).toString()
    } catch (_: PackageManager.NameNotFoundException) {
        packageId
    }
}
