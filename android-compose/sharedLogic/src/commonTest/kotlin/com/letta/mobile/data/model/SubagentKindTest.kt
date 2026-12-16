package com.letta.mobile.data.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SubagentKindTest {
    @Test
    fun capitalizedReflectionIsReflection() =
        assertEquals(SubagentKind.Reflection, SubagentKind.fromWire("Reflection"))

    @Test
    fun reflectionIntegrationIsReflection() =
        assertEquals(SubagentKind.Reflection, SubagentKind.fromWire("Reflection integration"))

    @Test
    fun lowercaseReflectionIsReflection() =
        assertEquals(SubagentKind.Reflection, SubagentKind.fromWire("reflection"))

    @Test
    fun surroundingWhitespaceIsTrimmed() =
        assertEquals(SubagentKind.Reflection, SubagentKind.fromWire("  Reflection "))

    @Test
    fun generalPurposeIsClassified() =
        assertEquals(SubagentKind.GeneralPurpose, SubagentKind.fromWire("General-purpose"))

    @Test
    fun forkIsClassified() = assertEquals(SubagentKind.Fork, SubagentKind.fromWire("Fork"))

    @Test
    fun recallIsClassified() = assertEquals(SubagentKind.Recall, SubagentKind.fromWire("Recall"))

    @Test
    fun nullAndEmptyAreOther() {
        assertEquals(SubagentKind.Other, SubagentKind.fromWire(null))
        assertEquals(SubagentKind.Other, SubagentKind.fromWire(""))
    }

    @Test
    fun onlyReflectionIsBackground() {
        assertTrue(SubagentKind.Reflection.isBackground)
        assertFalse(SubagentKind.GeneralPurpose.isBackground)
        assertFalse(SubagentKind.Fork.isBackground)
        assertFalse(SubagentKind.Recall.isBackground)
        assertFalse(SubagentKind.Other.isBackground)
    }
}
