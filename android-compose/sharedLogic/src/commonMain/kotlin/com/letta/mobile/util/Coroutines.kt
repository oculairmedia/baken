package com.letta.mobile.util

import kotlin.coroutines.cancellation.CancellationException

/**
 * letta-mobile-xtlj1 (Kotlin Multiplatform cancellation helper):
 *
 * Runs [block] inside `runCatching`, then re-throws any [CancellationException]
 * that surfaces before the on-failure branch can swallow it. The shared
 * `runCatching { … }.onFailure { … }.getOrNull()` shape otherwise treats a
 * coroutine cancellation as an ordinary failure: the failure callback runs,
 * telemetry logs a misleading event, and the function returns the fallback
 * value instead of propagating the cancellation. That silently corrupts both
 * shutdown semantics (per-connection handlers never complete, parent scope
 * cancellation hangs) AND the telemetry stream's signal-to-noise ratio
 * (every clean shutdown emits false-positive `a2a.recv_failed` events).
 *
 * Use this helper instead of bare `runCatching { … }` inside any `suspend fun`
 * where the catch path would otherwise be indistinguishable from real errors.
 *
 * Synchronous callers (non-`suspend`) can keep using bare `runCatching` — this
 * helper's behaviour for non-coroutine code is identical to `runCatching` and
 * the re-throw is just defensive in case the future caller is invoked from a
 * coroutine context.
 *
 * Cancellation type note: we use [kotlin.coroutines.cancellation.CancellationException]
 * (the multiplatform one from `kotlinx-coroutines`), NOT
 * `java.util.concurrent.CancellationException` (JVM-only). This is forward-
 * compatible with `commonMain` callers on Kotlin/Native.
 */
internal inline fun <T> runCatchingReThrowingCancellation(block: () -> T): Result<T> =
    runCatching(block).onFailure { if (it is CancellationException) throw it }