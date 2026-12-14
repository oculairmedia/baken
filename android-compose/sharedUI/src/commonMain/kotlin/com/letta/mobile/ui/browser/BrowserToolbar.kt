package com.letta.mobile.ui.browser

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.letta.mobile.ui.icons.LettaIcons

private val browserUrlPattern = Regex("https?://[^/@?#\\s\\\\]+(?:[/?#][^\\s\\\\]*)?", RegexOption.IGNORE_CASE)

internal fun isBrowserUrl(url: String): Boolean = browserUrlPattern.matches(url)

internal class BrowserPaneControls {
    var state by mutableStateOf(BrowserToolbarState())
        private set

    private var actions = BrowserToolbarActions()

    fun bind(state: BrowserToolbarState, actions: BrowserToolbarActions) {
        this.state = state
        this.actions = actions
    }

    fun back() = actions.back()
    fun forward() = actions.forward()
    fun reload() = actions.reload()
    fun stop() = actions.stop()
    fun navigate(url: String) {
        if (isBrowserUrl(url)) actions.navigate(url)
    }
}

internal data class BrowserToolbarState(
    val currentUrl: String = "",
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val isLoading: Boolean = false,
    val error: String? = null,
)

internal class BrowserToolbarActions(
    val back: () -> Unit = {},
    val forward: () -> Unit = {},
    val reload: () -> Unit = {},
    val stop: () -> Unit = {},
    val navigate: (String) -> Unit = {},
    val openExternal: (String) -> Unit = {},
)

@Composable
internal fun BrowserToolbar(
    initialUrl: String,
    state: BrowserToolbarState,
    actions: BrowserToolbarActions,
    modifier: Modifier = Modifier,
) {
    val currentUrl = state.currentUrl.takeIf(::isBrowserUrl) ?: initialUrl
    var draft by remember(initialUrl) { mutableStateOf<String?>(null) }
    var invalid by remember(initialUrl) { mutableStateOf(false) }
    Column(modifier.fillMaxWidth()) {
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            BrowserToolbarButton("Back", LettaIcons.ArrowBack, state.canGoBack, actions.back)
            BrowserToolbarButton("Forward", LettaIcons.ArrowForward, state.canGoForward, actions.forward)
            BrowserToolbarButton(
                if (state.isLoading) "Stop loading" else "Reload",
                if (state.isLoading) LettaIcons.Close else LettaIcons.Refresh,
                enabled = true,
                onClick = if (state.isLoading) actions.stop else actions.reload,
            )
            OutlinedTextField(
                value = draft ?: currentUrl,
                onValueChange = { draft = it; invalid = false },
                isError = invalid,
                modifier = Modifier.weight(1f).semantics { contentDescription = "Browser address" },
                singleLine = true,
                label = { Text("Address") },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = {
                    val target = (draft ?: currentUrl).trim()
                    invalid = !isBrowserUrl(target)
                    if (!invalid) {
                        draft = null
                        actions.navigate(target)
                    }
                }),
            )
            BrowserToolbarButton("Open externally", LettaIcons.ExternalLink, true) {
                actions.openExternal(currentUrl)
            }
        }
        if (invalid) Text("Enter an http:// or https:// address.") else state.error?.let { Text("Load failed: $it") }
    }
}

@Composable
private fun BrowserToolbarButton(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.semantics { contentDescription = label }) {
        Icon(icon, contentDescription = null)
    }
}
