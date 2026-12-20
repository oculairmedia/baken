package ca.oculair.baken.architecture

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.io.path.readText

/**
 * Regression guard for letta-mobile-50p2: ChatPushService must use the quota-exempt
 * `remoteMessaging` foreground service type (never `dataSync`, which exhausts the Android 14+
 * 6-hour daily quota and crashes with ForegroundServiceStartNotAllowedException).
 */
class ChatPushServiceManifestGuardTest {
    private val projectRoot: Path = Path.of(requireNotNull(System.getProperty("architecture.projectRoot")))

    @Test
    fun `ChatPushService declares remoteMessaging foreground service type and never dataSync`() {
        val manifestWithoutComments = projectRoot
            .resolve("android-compose/app/src/main/AndroidManifest.xml")
            .readText()
            .replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")

        assertTrue(
            manifestWithoutComments.contains("android.permission.FOREGROUND_SERVICE_REMOTE_MESSAGING"),
            "AndroidManifest must declare FOREGROUND_SERVICE_REMOTE_MESSAGING",
        )
        assertFalse(
            manifestWithoutComments.contains("android.permission.FOREGROUND_SERVICE_DATA_SYNC"),
            "AndroidManifest must not declare FOREGROUND_SERVICE_DATA_SYNC (6h quota crash on Android 14+)",
        )
        assertTrue(
            Regex(
                """<service[^>]*android:name="ca\.oculair\.baken\.channel\.ChatPushService"[^>]*android:foregroundServiceType="remoteMessaging"""",
                RegexOption.DOT_MATCHES_ALL,
            ).containsMatchIn(manifestWithoutComments),
            "ChatPushService must declare android:foregroundServiceType=\"remoteMessaging\"",
        )

        val serviceSource = projectRoot
            .resolve("android-compose/app/src/main/java/ca/oculair/baken/channel/ChatPushService.kt")
            .readText()
            .replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("""//.*"""), "")

        assertTrue(
            serviceSource.contains("ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING"),
            "ChatPushService must startForeground with FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING",
        )
        assertFalse(
            serviceSource.contains("FOREGROUND_SERVICE_TYPE_DATA_SYNC"),
            "ChatPushService must not reference FOREGROUND_SERVICE_TYPE_DATA_SYNC",
        )
    }
}
