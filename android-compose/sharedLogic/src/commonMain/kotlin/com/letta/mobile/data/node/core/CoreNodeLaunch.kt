package com.letta.mobile.data.node.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

internal object CoreNodeLaunch {
    fun identityRequested(property: String?, env: String?): Boolean =
        (property ?: env)?.trim()?.equals("identity", ignoreCase = true) == true

    /** Discovery is a separate opt-in. The identity probe never opens a network listener. */
    fun networkRequested(property: String?, env: String?): Boolean =
        (property ?: env)?.trim()?.equals("network", ignoreCase = true) == true

    fun resetIdentity(scope: CoroutineScope, shutdown: (suspend () -> Unit)?, reset: () -> Unit) {
        if (shutdown == null) {
            reset()
        } else {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                shutdown()
                reset()
            }
        }
    }
}
