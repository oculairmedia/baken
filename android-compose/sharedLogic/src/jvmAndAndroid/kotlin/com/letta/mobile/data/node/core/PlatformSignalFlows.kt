package com.letta.mobile.data.node.core

import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * A platform listener as a cold [PlatformSignals] stream: collecting calls [register] with the
 * callback to install, every callback emits one value, and the collector going away calls the
 * removal [register] returned. Conflated, so a burst of changes reaches the core as the latest.
 */
fun <T> platformCallbackSignals(register: (emit: (T) -> Unit) -> (() -> Unit)): Flow<T> = callbackFlow {
    val unregister = register { value -> trySend(value) }
    awaitClose { unregister() }
}.conflate()

/** One [Unit] per connectivity callback, for [PlatformSignals.networkChanges]. */
fun networkChangeSignals(register: (onChange: () -> Unit) -> (() -> Unit)): Flow<Unit> =
    platformCallbackSignals { emit -> register { emit(Unit) } }

/** Whether the app is in the foreground, from its process-wide started state, without repeats. */
fun foregroundSignals(started: Flow<Boolean>): Flow<Boolean> = started.distinctUntilChanged()
