package com.letta.mobile.ui.text

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import dev.nucleusframework.application.contextmenu.NativeContextMenuProvider
import dev.nucleusframework.application.spellcheck.SpellcheckContextMenu
import dev.nucleusframework.spellcheck.SpellChecker
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Warms the default system dictionary without blocking the desktop window's event loop. */
@Composable
fun WarmDesktopSpellcheck() {
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { SpellChecker.ensureSession(Locale.getDefault()) }
    }
}

/** Uses the system language checker for fields that opt in within this desktop window. */
@Composable
internal fun ProvideDesktopSpellcheck(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalSpellcheckTextFieldWrapper provides NativeSpellcheckTextFieldWrapper, content = content)
}

/** Installs the native menus and spelling support for the separate Quick Query prompt window. */
@Composable
fun DesktopPromptSpellcheck(content: @Composable () -> Unit) {
    NativeContextMenuProvider(enabled = true) { ProvideDesktopSpellcheck(content) }
}

private object NativeSpellcheckTextFieldWrapper : SpellcheckTextFieldWrapper {
    @Composable
    override fun Text(value: String, onCorrection: (String) -> Unit, content: @Composable () -> Unit) {
        SpellcheckContextMenu(text = value, onTextChange = onCorrection, content = content)
    }

    @Composable
    override fun Field(state: TextFieldState, content: @Composable () -> Unit) {
        SpellcheckContextMenu(state = state, content = content)
    }
}
