package com.letta.mobile.ui.chat.taskslots

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf

class ComposerTaskRow(
    val key: String,
    val processIds: Set<String>,
    val content: @Composable (@Composable () -> Unit) -> Unit,
)

internal val LocalComposerSubagents = compositionLocalOf { emptyList<ComposerTaskRow>() }

@Composable
fun ProvideComposerTaskRows(rows: List<ComposerTaskRow>, content: @Composable () -> Unit) =
    CompositionLocalProvider(LocalComposerSubagents provides rows, content = content)

