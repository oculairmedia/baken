package ca.oculair.baken.ui.plugin

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import ca.oculair.baken.data.plugin.runtimeview.RuntimeViewBinding
import ca.oculair.baken.data.plugin.runtimeview.RuntimeViewDescriptor
import ca.oculair.baken.data.plugin.runtimeview.RuntimeViewObject

/** Native, trusted shared renderer. Report recoverable rendering/subscription failures through the failure callback. */
typealias RuntimeObjectViewRenderer = @Composable (
    value: RuntimeViewObject,
    binding: RuntimeViewBinding,
    modifier: Modifier,
    fail: (String) -> Unit,
) -> Unit

/** Registered by host code; document configuration cannot manufacture an implementation. */
class RuntimeObjectView(val descriptor: RuntimeViewDescriptor, val render: RuntimeObjectViewRenderer)

