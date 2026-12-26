package ca.oculair.baken.ui.chat.render

import ca.oculair.baken.util.attr
import androidx.compose.ui.unit.LayoutDirection

internal data class ChatMessageGeometryBucket(
    val renderKey: String,
    val widthPx: Int,
    val densityBucket: Int,
    val fontScaleBucket: Int,
    val chatFontScaleBucket: Int,
    val layoutDirection: LayoutDirection,
    val chatMode: String,
    val expansionHash: Int,
)

internal data class ChatRenderItemGeometrySignature(
    val bucket: ChatMessageGeometryBucket,
    val contentLength: Int,
    val contentHash: Int,
)

internal class ChatMessageGeometryState(
    private val maxEntries: Int = 240,
) {
    init {
        // letta-mobile-1260 (CodeRabbit review): reject negative capacity so
        // the trim loop never permanently satisfies `size > maxEntries` (which
        // would loop forever on every insert). Zero is allowed as a legitimate
        // "never cache anything" mode — the trim loop simply evicts whatever
        // was just inserted, matching the post-insertion > maxEntries check.
        require(maxEntries >= 0) {
            "maxEntries must be >= 0 (got $maxEntries)"
        }
    }
    // Insertion-order linked map (commonMain-safe). Lookups must not reorder
    // entries — access-order promotion defeated per-frame dedup on recycled
    // slots. Evict oldest-by-insertion when full.
    private val exactHeights = linkedMapOf<ChatRenderItemGeometrySignature, Int>()
    // letta-mobile-cache-probe: counters for the GeometryCache telemetry events.
    // Total call counts (write + read) without per-call overhead; sampled
    // events (1/16 of writes, every read) keep the log noise low while
    // preserving the hit/miss ratio.
    private var recordMeasurementsTotal: Long = 0
    private var readsTotal: Long = 0
    private var readsHits: Long = 0

    /**
     * Records a measured height for [signature]. Skips the write when the
     * stored height is already exactly [heightPx] — this dedups per-frame
     * `onSizeChanged` callbacks during scroll for items whose measured size
     * has not changed.
     *
     * The backing cache is insertion-order so the dedup's `get` lookup does
     * NOT promote the signature to the MRU position. Recency-based eviction
     * is not desired here; the cache only needs to be bounded by size and
     * evict old-by-insertion when full.
     */
    fun recordMeasuredHeight(
        signature: ChatRenderItemGeometrySignature,
        heightPx: Int,
    ) {
        val safeHeight = heightPx.coerceAtLeast(0)
        if (exactHeights[signature] == safeHeight) {
            // letta-mobile-cache-probe: dedup-write path. Same signature + same
            // height = the producer is re-emitting (per-frame onSizeChanged).
            // Sampled (1/16) to avoid telemetry being itself the bottleneck.
            if (recordMeasurementsTotal and 0xFL == 0L) {
                ca.oculair.baken.util.Telemetry.event(
                    "GeometryCache", "write.dedup",
                    "renderKey" attr signature.bucket.renderKey,
                    "size" attr exactHeights.size,
                )
            }
            recordMeasurementsTotal++
            return
        }
        val isNew = signature !in exactHeights
        exactHeights[signature] = safeHeight
        if (isNew) {
            while (exactHeights.size > maxEntries) {
                exactHeights.remove(exactHeights.keys.first())
            }
        }
        recordMeasurementsTotal++
        if (recordMeasurementsTotal and 0xFL == 0L) {
            ca.oculair.baken.util.Telemetry.event(
                "GeometryCache", "write.insert",
                "renderKey" attr signature.bucket.renderKey,
                "isNew" attr isNew,
                "size" attr exactHeights.size,
            )
        }
    }

    /**
     * Test-only probe for the number of cached exact heights. Used by the LRU
     * eviction test; not part of the supported runtime API but exposed so
     * callers in other modules can assert against the LRU bound without
     * reaching into internals.
     */
    fun exactHeightsSize(): Int = exactHeights.size

    /**
     * Test-only probe: whether [signature] is currently cached. Used by
     * eviction tests (in `:feature-chat`) to assert which signatures survive
     * and which get evicted by the insertion-order bound. Not part of the
     * supported runtime API; do not call from production code.
     */
    fun contains(signature: ChatRenderItemGeometrySignature): Boolean =
        exactHeights.containsKey(signature)

    /**
     * Test-only probe: the cached height for [signature], or `null` if not
     * cached. Used by eviction tests (in `:feature-chat`) to assert that
     * surviving entries still hold their previously-recorded height. Not part
     * of the supported runtime API; do not call from production code.
     */
    fun heightFor(signature: ChatRenderItemGeometrySignature): Int? {
        val cached = exactHeights[signature]
        readsTotal++
        val isHit = cached != null
        if (isHit) readsHits++
        // letta-mobile-cache-probe: full event (no sampling) on reads because
        // production read traffic is the question we're trying to answer.
        // If readsTotal goes up over time while readsHits stays at zero, the
        // cache is write-only and the re-measurement cost is fully paid.
        ca.oculair.baken.util.Telemetry.event(
            "GeometryCache", "read",
            "renderKey" attr signature.bucket.renderKey,
            "hit" attr isHit,
            "readsTotal" attr readsTotal,
            "readsHits" attr readsHits,
        )
        return cached
    }
}
