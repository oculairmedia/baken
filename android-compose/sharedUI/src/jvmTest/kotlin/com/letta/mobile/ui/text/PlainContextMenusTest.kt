@file:OptIn(ExperimentalTestApi::class, ExperimentalFoundationApi::class)

package com.letta.mobile.ui.text

import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.ContextMenuRepresentation
import androidx.compose.foundation.ContextMenuState
import androidx.compose.foundation.DefaultContextMenuRepresentation
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalContextMenuRepresentation
import androidx.compose.foundation.text.LocalTextContextMenu
import androidx.compose.foundation.text.TextContextMenu
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertSame

class PlainContextMenusTest {
    /** Stands in for the host's native-styled menus, which the window installs above the content. */
    private object HostMenu : ContextMenuRepresentation {
        @Composable
        override fun Representation(state: ContextMenuState, items: () -> List<ContextMenuItem>) = Unit
    }

    private object HostTextMenu : TextContextMenu {
        @Composable
        override fun Area(textManager: TextContextMenu.TextManager, state: ContextMenuState, content: @Composable () -> Unit) = content()
    }

    private fun seen(enabled: Boolean): Pair<ContextMenuRepresentation, TextContextMenu> {
        var menus: Pair<ContextMenuRepresentation, TextContextMenu>? = null
        runComposeUiTest {
            setContent {
                CompositionLocalProvider(LocalContextMenuRepresentation provides HostMenu, LocalTextContextMenu provides HostTextMenu) {
                    PlainContextMenus(enabled) { menus = LocalContextMenuRepresentation.current to LocalTextContextMenu.current }
                }
            }
            waitForIdle()
        }
        return checkNotNull(menus)
    }

    @Test
    fun enabledReplacesTheHostMenusWithComposeOwn() {
        val (menu, textMenu) = seen(enabled = true)
        assertIs<DefaultContextMenuRepresentation>(menu)
        assertSame(TextContextMenu.Default, textMenu)
    }

    @Test
    fun disabledKeepsTheHostMenus() {
        val (menu, textMenu) = seen(enabled = false)
        assertSame(HostMenu, menu)
        assertSame(HostTextMenu, textMenu)
    }
}
