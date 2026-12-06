package com.letta.mobile.ui.text

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue

/** What a host may add around editable text without owning its value or edit policy. */
internal interface SpellcheckTextFieldWrapper {
    @Composable
    fun Text(value: String, onCorrection: (String) -> Unit, content: @Composable () -> Unit)

    @Composable
    fun Field(state: TextFieldState, content: @Composable () -> Unit)
}

internal val LocalSpellcheckTextFieldWrapper = staticCompositionLocalOf<SpellcheckTextFieldWrapper?> { null }

@Composable
internal fun SpellcheckTextField(
    value: String,
    onCorrection: (String) -> Unit,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    val wrapper = LocalSpellcheckTextFieldWrapper.current
    if (enabled && wrapper != null) wrapper.Text(value, onCorrection, content) else content()
}

@Composable
internal fun SpellcheckTextField(state: TextFieldState, content: @Composable () -> Unit) {
    val wrapper = LocalSpellcheckTextFieldWrapper.current
    if (wrapper != null) wrapper.Field(state, content) else content()
}

/** Applies one correction while keeping selection and any IME span outside the changed text. */
internal fun TextFieldValue.withSpellingCorrection(corrected: String): TextFieldValue {
    if (corrected == text) return this
    val start = text.commonPrefixWith(corrected).length
    val tail = text.substring(start).commonSuffixWith(corrected.substring(start)).length
    val previousEnd = text.length - tail
    val correctedEnd = corrected.length - tail
    fun move(offset: Int): Int = when {
        offset <= start -> offset
        offset < previousEnd -> correctedEnd
        else -> offset + correctedEnd - previousEnd
    }
    fun adjust(range: TextRange) = TextRange(move(range.start), move(range.end))
    return copy(
        text = corrected,
        selection = adjust(selection),
        composition = composition?.takeIf { it.max <= start || it.min >= previousEnd }?.let(::adjust),
    )
}
