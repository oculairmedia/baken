package ca.oculair.baken.data.node.core

import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map

/**
 * Whether the app is in the foreground, for [PlatformSignals.foreground], from the started state of
 * whatever runs the node (some activity visible): the first reading, then each change.
 */
internal fun foregroundSignals(started: Flow<Boolean>): Flow<Boolean> = started.distinctUntilChanged()

/**
 * One network change per change of the platform's connectivity [readings] after the first one, for
 * [PlatformSignals.networkChanges]: the first reading is where the node starts, and a reading equal
 * to the last one is no change. A platform supplies only its raw readings (Android: the default
 * network, null while there is none; desktop: whether it is connected, unknown readings left out).
 */
internal fun <T> networkChangesAfterFirstReading(readings: Flow<T>): Flow<Unit> = readings.distinctUntilChanged().drop(1).map { }

/** Collect a platform listener from its initial reading until the collector leaves. */
internal fun <T> networkChangeSignals(register: (emit: (T) -> Unit) -> (() -> Unit)): Flow<Unit> =
    networkChangesAfterFirstReading(callbackFlow<T> {
        val unregister = register { value -> trySend(value) }
        awaitClose { unregister() }
    })
