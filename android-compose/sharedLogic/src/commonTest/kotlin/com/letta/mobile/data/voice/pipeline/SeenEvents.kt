package com.letta.mobile.data.voice.pipeline

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/** A list a test appends to from one coroutine and reads from another, on any target. */
internal class SeenEvents<T> {
    private val lock = SynchronizedObject()
    private val items = mutableListOf<T>()

    /** Adds [item]. */
    fun add(item: T) {
        synchronized(lock) { items += item }
    }

    /** A copy of what was added so far. */
    fun snapshot(): List<T> = synchronized(lock) { items.toList() }
}
