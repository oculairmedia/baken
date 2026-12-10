package com.letta.mobile.data.node.core

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/**
 * The desktop's [PlatformSignals] for the core node.
 *
 * Every change of [connectivity] after its first reading is a network change, so the node's Iroh
 * endpoint re-probes its paths at once instead of waiting for a timeout. Unknown readings (null)
 * are skipped. A desktop app keeps running when its window is hidden or in the tray, so the node is
 * always in the foreground.
 */
fun desktopPlatformSignals(connectivity: Flow<Boolean?>): PlatformSignals = PlatformSignals(
    foreground = flowOf(true),
    networkChanges = connectivity.filterNotNull().distinctUntilChanged().drop(1).map { },
)
