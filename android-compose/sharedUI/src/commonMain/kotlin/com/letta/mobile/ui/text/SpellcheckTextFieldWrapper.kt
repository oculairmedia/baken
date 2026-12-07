package com.letta.mobile.ui.text

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable

/** What a host may add around editable text without owning its value or edit policy. */
internal interface SpellcheckTextFieldWrapper {
    @Composable
    fun Text(value: String, onCorrection: (String) -> Unit, content: @Composable () -> Unit)

    @Composable
    fun Field(state: TextFieldState, content: @Composable () -> Unit)
}
