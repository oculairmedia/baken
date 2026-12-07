package com.letta.mobile.data.push.policy

import com.letta.mobile.data.push.PushDistributorInfo
import com.letta.mobile.data.push.PushTransportStatus
import com.letta.mobile.data.settings.SettingsOption
import com.letta.mobile.data.settings.SettingsRow
import com.letta.mobile.data.settings.SettingsSectionModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PushDeliverySettingsTest {
    @Test
    fun distributorChoicesWithTheSameDisplayLabelKeepTheirOwnIds() {
        val selected = mutableListOf<String>()
        val section = section(actions = PushSettingsActions({}, { selected += it }, {}))
        val distributor = assertIs<SettingsRow.Choice>(section.rows.single { it.key == "push-distributor" })

        assertEquals(
            listOf(SettingsOption("distributor-a", "Push"), SettingsOption("distributor-b", "Push")),
            distributor.options,
        )
        assertEquals("distributor-b", distributor.selected)
        assertTrue(distributor.alwaysList)
        assertTrue(resyncEnabled(section))
        distributor.onSelect(distributor.options.first().key)
        assertEquals(listOf("distributor-a"), selected)
    }

    @Test
    fun deniedPermissionPausesDeliveryAndDisablesResyncEvenWhenRegistered() {
        val section = section(notificationsAllowed = false)

        assertEquals("Notifications paused", deliveryStatus(section))
        assertFalse(resyncEnabled(section))
    }

    @Test
    fun disabledModePausesDeliveryHidesDistributorsAndLeavesModeSelectable() {
        val section = section(mode = BackgroundPushPreference.Disabled)
        val deliveryMode = assertIs<SettingsRow.Choice>(section.rows.single { it.key == "push-mode" })

        assertEquals("Notifications paused", deliveryStatus(section))
        assertFalse(section.rows.any { it.key == "push-distributor" })
        assertFalse(resyncEnabled(section))
        assertTrue(deliveryMode.enabled)
        assertEquals(BackgroundPushPreference.Disabled.name, deliveryMode.selected)
    }

    private fun section(
        mode: BackgroundPushPreference = BackgroundPushPreference.Auto,
        notificationsAllowed: Boolean = true,
        actions: PushSettingsActions = PushSettingsActions({}, {}, {}),
    ): SettingsSectionModel = pushDeliverySection(
        PushDeliverySettingsState(
            mode = mode,
            status = PushTransportStatus.Active("Push", isEmbeddedFcm = false),
            distributors = listOf(
                PushDistributorInfo("distributor-a", "Push", isEmbeddedFcm = false),
                PushDistributorInfo("distributor-b", "Push", isEmbeddedFcm = false),
            ),
            selectedDistributorId = "distributor-b",
            notificationsAllowed = notificationsAllowed,
        ),
        actions,
    )

    private fun deliveryStatus(section: SettingsSectionModel): String =
        assertIs<SettingsRow.Status>(section.rows.single { it.key == "push-state" }).status.text

    private fun resyncEnabled(section: SettingsSectionModel): Boolean =
        assertIs<SettingsRow.Actions>(section.rows.single { it.key == "push-sync-actions" })
            .actions.single { it.key == "push-sync" }.enabled
}
