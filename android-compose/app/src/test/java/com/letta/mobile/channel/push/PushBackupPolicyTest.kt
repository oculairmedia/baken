package com.letta.mobile.channel.push

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import ca.oculair.meridian.R
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class PushBackupPolicyTest {
    @Test
    fun allBackupAndTransferPoliciesExcludeDeviceBoundPushState() {
        val legacy = exclusionsByScope(R.xml.backup_rules)
        assertExcluded(legacy, "full-backup-content")

        val modern = exclusionsByScope(R.xml.data_extraction_rules)
        assertExcluded(modern, "cloud-backup")
        assertExcluded(modern, "device-transfer")
    }

    private fun assertExcluded(rules: Map<String, Set<Pair<String, String>>>, scope: String) {
        val missing = PushStateFiles - rules[scope].orEmpty()
        assertTrue("Missing exclusions for $scope: $missing", missing.isEmpty())
    }

    private fun exclusionsByScope(resource: Int): Map<String, Set<Pair<String, String>>> {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val rules = mutableMapOf<String, MutableSet<Pair<String, String>>>()
        context.resources.getXml(resource).use { xml ->
            var scope = ""
            while (xml.next() != XmlPullParser.END_DOCUMENT) {
                if (xml.eventType != XmlPullParser.START_TAG) continue
                when (xml.name) {
                    "full-backup-content", "cloud-backup", "device-transfer" -> scope = xml.name
                    "exclude" -> rules.getOrPut(scope, ::mutableSetOf).add(
                        requireNotNull(xml.getAttributeValue(null, "domain")) to requireNotNull(xml.getAttributeValue(null, "path")),
                    )
                }
            }
        }
        return rules
    }

    private companion object {
        val PushStateFiles = setOf(
            "sharedpref" to "unifiedpush.connector.xml",
            "sharedpref" to "UP-embedded_fcm.xml",
            "database" to "unifiedpush-connector",
            "database" to "unifiedpush-connector-wal",
            "database" to "unifiedpush-connector-shm",
            "database" to "unifiedpush-connector-journal",
        )
    }
}
