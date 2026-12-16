package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LiveContextTest {
    private val rows = Json.parseToJsonElement(
        """[{"id":"a","role":"assistant","content":[{"type":"text","text":"1. Linux\n2. Windows"}]},
            {"id":"u","role":"user","content":[{"type":"text","text":"No preference yet"}]}]""",
    ).jsonArray

    @Test fun preservesSpeakerAndOrder() = runTest {
        val context = assertNotNull(prepareLiveContext("call", "agent", "chat") { rows })
        val frame = Json.parseToJsonElement(context.frame()).jsonObject
        val text = frame.getValue("evidence").jsonPrimitive.content
        assertTrue(text.indexOf("user [u]") < text.indexOf("assistant [a]"))
        assertTrue(text.indexOf("Linux") < text.indexOf("Windows"))
        assertEquals("call:agent:chat:${frame.getValue("revision").jsonPrimitive.content}", context.binding)
    }

    @Test fun omitsChangedOrSlowSnapshot() = runTest {
        var count = 0
        assertNull(prepareLiveContext("call", "agent", "chat") { if (++count == 1) rows else null })
        assertNull(prepareLiveContext("call", "agent", "chat") { delay(2_000); rows })
    }

    @Test fun handshakeConsumesOnlyOnceAndDiscardsLatePreparation() = runTest {
        val context = assertNotNull(prepareLiveContext("call", "agent", "chat") { rows })
        val early = LiveContextSlot()
        early.publish(context)
        assertEquals(context, early.take())
        assertNull(early.take())
        early.publish(context)
        assertNull(early.take())
        val late = LiveContextSlot()
        assertNull(late.take())
        late.publish(context)
        assertNull(late.take())
    }
}
