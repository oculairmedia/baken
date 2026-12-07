package com.letta.mobile.ui.launcher

import kotlin.test.Test
import kotlin.test.assertEquals

class DesktopLauncherContractTest {
    @Test
    fun unpackagedWindowsWaitsForNativeHandleAndClearsItsInstalledOverlay() {
        var handle = 0L
        val backend = FakeWindowsBadges()
        val attention = WindowsLauncherAttention(false, "app", { handle }, backend)

        attention.start()
        attention.show()
        handle = 42L
        attention.show()
        handle = 0L
        attention.clear()
        attention.close()

        assertEquals(listOf("show-overlay:42", "clear-overlay:42"), backend.calls)
    }

    @Test
    fun appxUsesItsPackagedBadgeThroughDisposal() {
        val backend = FakeWindowsBadges()
        val attention = WindowsLauncherAttention(true, "app", { error("unexpected overlay") }, backend)

        attention.start()
        attention.show()
        attention.close()

        assertEquals(listOf("start:app", "show-packaged", "clear-packaged", "close-packaged"), backend.calls)
    }

    @Test
    fun linuxPublishesTheMenuAndClearsItAfterClearingAttention() {
        val backend = FakeLinuxLauncher()
        val launcher = LinuxLauncherSession(backend)

        launcher.start()
        launcher.setAttention(true)
        launcher.close()
        launcher.close()

        assertEquals(
            listOf("register", "install", "publish:true", "count:true", "count:false", "publish:false", "dispose", "unregister"),
            backend.calls,
        )
    }

    @Test
    fun linuxDisposesAnUnpublishedMenuAndSkipsUnavailableBus() {
        val blocked = FakeLinuxLauncher(canRegister = false)
        val unavailable = LinuxLauncherSession(blocked)
        unavailable.start()
        unavailable.setAttention(true)
        unavailable.close()
        assertEquals(listOf("register"), blocked.calls)

        val backend = FakeLinuxLauncher(canPublish = false)
        val launcher = LinuxLauncherSession(backend)
        launcher.start()
        launcher.close()
        assertEquals(
            listOf("register", "install", "publish:true", "dispose", "count:false", "unregister"),
            backend.calls,
        )
    }

    private class FakeWindowsBadges : WindowsBadges {
        val calls = mutableListOf<String>()

        override fun startPackaged(aumid: String): Boolean = true.also { calls += "start:$aumid" }
        override fun showPackaged() { calls += "show-packaged" }
        override fun clearPackaged() { calls += "clear-packaged" }
        override fun closePackaged() { calls += "close-packaged" }
        override fun showOverlay(handle: Long): Boolean = true.also { calls += "show-overlay:$handle" }
        override fun clearOverlay(handle: Long): Boolean = true.also { calls += "clear-overlay:$handle" }
    }

    private class FakeLinuxLauncher(
        private val canRegister: Boolean = true,
        private val canPublish: Boolean = true,
    ) : LinuxLauncherBackend {
        val calls = mutableListOf<String>()

        override fun register(): Boolean = canRegister.also { calls += "register" }
        override fun installMenu(): Boolean = true.also { calls += "install" }
        override fun publishMenu(visible: Boolean): Boolean = canPublish.also { calls += "publish:$visible" }
        override fun setCount(visible: Boolean) { calls += "count:$visible" }
        override fun disposeMenu() { calls += "dispose" }
        override fun unregister() { calls += "unregister" }
    }
}
