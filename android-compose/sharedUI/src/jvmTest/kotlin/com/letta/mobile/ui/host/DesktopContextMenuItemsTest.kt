@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.letta.mobile.ui.host

import com.letta.mobile.ui.components.foundation.LettaMenuItem
import com.letta.mobile.ui.icons.LettaIcons
import dev.nucleusframework.application.contextmenu.ContextMenuIcon
import dev.nucleusframework.application.contextmenu.NucleusContextMenuDivider
import dev.nucleusframework.application.contextmenu.NucleusContextMenuItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame

class DesktopContextMenuItemsTest {
    @Test
    fun nativeMenuKeepsOrderAndDisabledItemsAndSeparatesFinalDelete() {
        val clicks = mutableListOf<String>()
        val items = listOf(
            LettaMenuItem("Copy", icon = LettaIcons.Copy) { clicks += "copy" },
            LettaMenuItem("Delete", icon = LettaIcons.Delete, enabled = false) { clicks += "delete" },
        )

        val native = desktopContextMenuItems(items, native = true)
        val copy = assertIs<NucleusContextMenuItem>(native[0])
        assertEquals(ContextMenuIcon.Copy, copy.icon)
        assertSame(NucleusContextMenuDivider, native[1])
        assertFalse(assertIs<NucleusContextMenuItem>(native[2]).enabled)
        copy.onClick()

        val plain = desktopContextMenuItems(items, native = false)
        assertEquals(listOf("Copy"), plain.map { it.label })
        plain.single().onClick()
        assertEquals(listOf("copy", "copy"), clicks)
    }
}
