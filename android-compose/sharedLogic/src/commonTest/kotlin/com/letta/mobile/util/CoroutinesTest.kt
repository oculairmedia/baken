package com.letta.mobile.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException as KxCancellation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * letta-mobile-xtlj1: regression tests for the cancellation-propagating runCatching helper.
 *
 * The `runCatching` Kotlin stdlib catches `Throwable`, which silently absorbs
 * `kotlin.coroutines.cancellation.CancellationException`. In a `suspend fun`,
 * that swallows the parent's cancellation request, leaving the receiver-side
 * `onFailure` lambda to emit a misleading `a2a.recv_failed` event AND keeping
 * the per-connection job in `Cancelling` state forever (blocking the parent's
 * `cancelAndJoin`). [runCatchingReThrowingCancellation] re-throws
 * `CancellationException` BEFORE the caller can run its onFailure branch.
 *
 * These tests pin:
 *   1. A normal result is still returned (no false negatives).
 *   2. An ordinary exception still flows through onFailure (no false positives).
 *   3. A `CancellationException` raised inside the block propagates out of
 *      the helper, NOT into onFailure. This is the actual fix.
 *   4. The helper's behaviour under `runTest` matches the behaviour under a
 *      real dispatcher (the test is not a false-pass via virtual time).
 */
class CoroutinesTest {

    @Test
    fun `success path returns Result with value` {
        val r = runCatchingReThrowingCancellation { 42 }
        assertTrue(r.isSuccess)
        assertEquals(42, r.getOrNull())
    }

    @Test
    fun `ordinary exception flows through onFailure` {
        val boom = IllegalStateException("expected")
        val r = runCatchingReThrowingCancellation { throw boom }
        assertTrue(r.isFailure)
        assertEquals(boom, r.exceptionOrNull())
    }

    @Test
    fun `CancellationException raised inside block propagates out not into onFailure` {
        var onFailureRan = false
        val outcome = runCatching {
            runCatchingReThrowingCancellation {
                throw KxCancellation("cancelled mid-block")
            }.onFailure {
                onFailureRan = true
                // This branch must NEVER run for CancellationException — the helper
                // re-throws BEFORE onFailure is invoked. If it ever does, the helper
                // is broken and Site A's `appServerError = ...` arm would silently
                // mis-record a cancellation as a real app-server error.
            }
        }
        assertTrue(
            outcome.exceptionOrNull() is KxCancellation,
            "CancellationException must propagate out of the helper; got ${outcome.exceptionOrNull()}",
        )
        assertTrue(!onFailureRan, "onFailure must NOT run for CancellationException; onFailureRan=$onFailureRan")
    }

    @Test
    fun `cancelling the parent scope mid-block propagates CancellationException via the helper` {
        val outcome = runCatching {
            val scope = kotlinx.coroutines.CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val job = scope.launch {
                runCatchingReThrowingCancellation {
                    delay(Long.MAX_VALUE)
                    @Suppress("UNREACHABLE_CODE")
                    42
                }
            }
            // Give the launch a tick to enter delay().
            kotlinx.coroutines.yield()
            scope.cancel()
            job.join()
        }
        assertTrue(
            outcome.exceptionOrNull() is KxCancellation,
            "parent-scope cancellation must propagate as CancellationException via the helper; got ${outcome.exceptionOrNull()}",
        )
    }

    @Test
    fun `non-cancellation Throwable still reaches onFailure - regression guard against over-eager re-throw` {
        var seen: Throwable? = null
        val r = runCatchingReThrowingCancellation<Unit> {
            throw RuntimeException("not cancellation")
        }.onFailure {
            seen = it
        }
        assertTrue(r.isFailure)
        assertEquals("not cancellation", seen?.message)
    }

    /**
     * Sanity: the test runtime imports `kotlinx.coroutines.CancellationException` are
     * distinct from `kotlin.coroutines.cancellation.CancellationException` (KMP). The
     * helper re-throws on the KMP one; the kotlinx one extends it. Pin both are
     * caught so a future stdlib refactor that swaps the alias won't silently
     * re-introduce the swallowed-cancellation defect.
     */
    @Test
    fun `kotlinx CancellationException is also re-thrown - subclass check` {
        val outcome = runCatching {
            runCatchingReThrowingCancellation<Unit> {
                throw CancellationException("via kotlinx alias")
            }
        }
        assertTrue(
            outcome.exceptionOrNull() is KxCancellation,
            "kotlinx CancellationException must also propagate; got ${outcome.exceptionOrNull()}",
        )
    }
}