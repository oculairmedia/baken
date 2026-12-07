@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.letta.mobile.ui.text

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SpellcheckTextFieldTest {
    @Test
    fun correctionKeepsReversedSelectionAndMovesAnIndependentComposition() {
        val field = TextFieldValue("teh world", selection = TextRange(9, 4), composition = TextRange(4, 9))
        val corrected = field.withSpellingCorrection("tether world")
        assertEquals(TextRange(12, 7), corrected.selection)
        assertEquals(TextRange(7, 12), corrected.composition)

        val editingWord = field.copy(composition = TextRange(0, 3))
        assertNull(editingWord.withSpellingCorrection("the world").composition)
    }

    @Test
    fun fakeSuggestionsUseTheOwnersEditCallbackAndDisabledFieldsStayUntouched() = runComposeUiTest {
        val edits = mutableListOf<String>()
        setContent {
            CompositionLocalProvider(LocalSpellcheckTextFieldWrapper provides FakeSpellcheck) {
                SpellcheckTextField("teh", { edits += it }) {}
                SpellcheckTextField("teh", { edits += it }, enabled = false) {}
            }
        }
        runOnIdle { assertEquals(listOf("the"), edits) }
    }

    private object FakeSpellcheck : SpellcheckTextFieldWrapper {
        @Composable
        override fun Text(value: String, onCorrection: (String) -> Unit, content: @Composable () -> Unit) {
            SideEffect { onCorrection(value.replace("teh", "the")) }
            content()
        }

        @Composable
        override fun Field(state: TextFieldState, content: @Composable () -> Unit) = content()
    }
}
