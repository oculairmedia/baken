package com.letta.mobile.desktop

import com.letta.mobile.data.repository.modelcontrol.AdminRpcInvoker
import com.letta.mobile.data.repository.modelcontrol.ModelControlSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * letta-mobile-aq13k: Settings points at the Providers page only where the shell binds one (it does
 * so with a model-control session), so with none Settings keeps the Voice section itself.
 */
class DesktopProvidersEntryTest {
    @Test
    fun withoutModelControlThereIsNoProvidersEntry() {
        assertNull(desktopProvidersEntry(modelControl = null) {})
    }

    @Test
    fun withModelControlTheEntryOpensProviders() {
        var opened = 0
        val session = ModelControlSession(AdminRpcInvoker { _, _ -> null }, oauthHttp = null)

        val entry = assertNotNull(desktopProvidersEntry(session) { opened++ })
        entry()

        assertEquals(1, opened)
    }
}
