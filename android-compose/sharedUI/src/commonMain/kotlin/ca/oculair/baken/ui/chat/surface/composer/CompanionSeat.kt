package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import ca.oculair.baken.avatar.core.body.MascotEntrance
import ca.oculair.baken.avatar.core.body.MascotBodyTune
import ca.oculair.baken.ui.mascot.LocalMascotTransport
import ca.oculair.baken.ui.mascot.MascotSeat
import ca.oculair.baken.ui.mascot.MascotStage
import ca.oculair.baken.ui.mascot.mascotAvailable
import ca.oculair.baken.ui.input.pointerInputPassThrough
import ca.oculair.baken.ui.theme.ChatMascotDimens
import ca.oculair.baken.ui.theme.LocalReducedMotion
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter

/*
 * The chat page declares the agent's [MascotStage.COMPOSER_COMPANION] seat
 * exactly ONCE, and moves it.
 *
 * The transport keys seats by agent and stage, so two seats for the same stage overwrite each
 * other, and the first to leave removes the key while the other still stands there. When the
 * docked panel grew into the page (or folded down to the minimised dock) the composer, and the
 * seat inside it, was disposed and composed again: the transport lost the seat for a frame,
 * dropped the character and brought its scene up again - a visible blink - and the companion
 * slot closed and reopened under it.
 *
 * Now the places the companion can stand (the open panel's badge, the minimised dock's spot, the
 * page composer's slot) only report where they are, and one seat drawn over the page follows
 * them: between the docked and the page layer by the morph's progress. When the docked spot
 * changes hands at rest (the dock folding to its bar, or opening again) the seat goes straight to
 * the new spot and the character is handed off there ([MascotTransport.handOff]): a short exit
 * where it stood, a quick entrance where it now stands, no travel between them.
 */

/** Which layer of the page an anchor belongs to. */
internal enum class CompanionLayer { Docked, Page }

/**
 * Identifies one place that reports a companion spot. It is compared by identity only: two anchors
 * of the same layer (the composer leaving while the next one arrives) never clear each other.
 */
internal class CompanionAnchorOwner

/** Where the companion may stand in each layer, in window coordinates. */
@Stable
internal class CompanionSeatAnchors {
    /** One reporter's spot; [owner] tells two reporters of the same layer apart. */
    internal data class Anchor(val owner: CompanionAnchorOwner, val rect: Rect)

    var docked: Anchor? by mutableStateOf(null)
        private set
    var page: Anchor? by mutableStateOf(null)
        private set

    /**
     * How much of the companion shows at the page's spot, 0..1: the Touch
     * page raises it above the bar only while the agent works, as the legacy Android composer did.
     */
    var pageShown: Float by mutableFloatStateOf(1f)

    /** Some spot has been reported: from then on the seat stays declared. */
    var anchored: Boolean by mutableStateOf(false)
        private set

    fun report(layer: CompanionLayer, owner: CompanionAnchorOwner, rect: Rect) {
        val next = Anchor(owner, rect)
        when (layer) {
            CompanionLayer.Docked -> if (docked != next) docked = next
            CompanionLayer.Page -> if (page != next) page = next
        }
        if (!anchored) anchored = true
    }

    fun clear(layer: CompanionLayer, owner: CompanionAnchorOwner) {
        when (layer) {
            CompanionLayer.Docked -> if (docked?.owner === owner) docked = null
            CompanionLayer.Page -> if (page?.owner === owner) page = null
        }
    }
}

/** The page's anchors; null outside a chat page, where each composer declares its own seat. */
internal val LocalCompanionSeatAnchors = staticCompositionLocalOf<CompanionSeatAnchors?> { null }

/** The layer a composer is drawn in. */
internal val LocalCompanionLayer = staticCompositionLocalOf { CompanionLayer.Docked }

/**
 * Reserves the companion's box here, [size] square, and reports it to [anchors]. Draws nothing:
 * the page's one seat ([CompanionSeatOverlay]) stands over it, scaled to [size] (the docked
 * panel's badge seats it smaller than the composer does).
 */
@Composable
internal fun CompanionSeatAnchor(
    anchors: CompanionSeatAnchors,
    modifier: Modifier = Modifier,
    size: Dp = ChatMascotDimens.composerCompanion,
) {
    val layer = LocalCompanionLayer.current
    val owner = remember { CompanionAnchorOwner() }
    DisposableEffect(anchors, layer, owner) {
        onDispose { anchors.clear(layer, owner) }
    }
    Box(
        modifier
            .requiredSize(size)
            .onGloballyPositioned { anchors.report(layer, owner, it.placeInWindow()) },
    )
}

/**
 * Where this spot stands in the window, whether or not anything clips it. A spot folded away (the Touch slot above the
 * resting bar) has no visible bounds: clipped, it would report the window's corner, and the character would fly there.
 */
private fun LayoutCoordinates.placeInWindow(): Rect =
    Rect(localToWindow(Offset.Zero), localToWindow(Offset(size.width.toFloat(), size.height.toFloat())))

/**
 * The page's one [MascotStage.COMPOSER_COMPANION] seat, laid over the whole page. It stands at
 * the docked anchor, the page anchor, or between them by [pageWeight] (0 docked .. 1 page) while
 * both are on screen. It is read at placement time, so following the morph relayouts without
 * recomposing.
 */
@Composable
internal fun CompanionSeatOverlay(
    anchors: CompanionSeatAnchors,
    agentId: String?,
    pageWeight: () -> Float,
    onClick: (() -> Unit)?,
    onEdit: (() -> Unit)?,
    modifier: Modifier = Modifier,
    /** Moves the docked chat when the character is grabbed while seated on it (not on the page). */
    onDockDrag: ((dxDp: Float, dyDp: Float) -> Unit)? = null,
) {
    if (agentId == null || !mascotAvailable(agentId) || !anchors.anchored) return
    val glide = rememberMorphGlide()
    val animate = !LocalReducedMotion.current
    val transport = LocalMascotTransport.current
    val placement = remember(anchors, glide) { SeatPlacement(anchors, glide) }
    placement.animate = animate
    placement.handOff = { from -> transport.handOff(agentId, from) }
    // Where the seat answers nothing (over the Touch chat head) the character must not take what
    // lands on it: with no transport layer the seat draws the live mascot itself, and its
    // renderer's pointer filter, though it consumes nothing, is a hit that ends the page's hit test
    // here, so the head under it never saw its drag, tap or long press (letta-mobile-bglj6.1).
    val takesInput = onClick != null || onEdit != null || onDockDrag != null
    Box(
        modifier
            .fillMaxSize()
            .then(if (takesInput) Modifier else Modifier.pointerInputPassThrough())
            .onGloballyPositioned {
                val origin = it.positionInWindow()
                if (placement.origin != origin) placement.origin = origin
            },
    ) {
        MascotSeat(
            agentId = agentId,
            stage = MascotStage.COMPOSER_COMPANION,
            size = ChatMascotDimens.composerCompanion,
            modifier = Modifier.layout { measurable, _ ->
                val placeable = measurable.measure(Constraints())
                layout(placeable.width, placeable.height) {
                    val rect = placement.rect(pageWeight())
                    // The seat keeps its one size and is scaled to the anchor's (the badge's is
                    // smaller): the renderer is never resized while the seat moves between them.
                    val scale = if (placeable.width > 0 && rect.width > 0f) rect.width / placeable.width else 1f
                    // Where the page hides its companion (Touch, at rest) it fades and sinks away.
                    // Gone, it is still placed, at no size: an unplaced seat would leave its last
                    // bounds published (whole, under reduced motion), and the mascot layer would go
                    // on drawing it there and taking its taps over the bar.
                    val shown = (1f - pageWeight().coerceIn(0f, 1f) * (1f - anchors.pageShown)).coerceAtLeast(0f)
                    // Fully hidden collapses to nothing so the mascot layer publishes no bounds
                    // (TouchCompanionHiddenSeatTest). Appearing, it rises from the feet with one
                    // overshoot and a half-height rise; going, it sinks back the same way
                    // (letta-mobile-te3n1.3). Uniform: the layer reads the seat's bounds as a square.
                    val appearScale = MascotEntrance.scale(shown)
                    placeable.placeWithLayer(
                        (rect.center.x - placeable.width / 2f - placement.origin.x).roundToInt(),
                        (rect.center.y - placeable.height / 2f - placement.origin.y).roundToInt(),
                    ) {
                        transformOrigin = TransformOrigin(pivotFractionX = 0.5f, pivotFractionY = 1f)
                        scaleX = scale * appearScale
                        scaleY = scale * appearScale
                        // Feet-pivot scale would drop the visual centre; lift by the unused
                        // (1 - scale) so a smaller badge still sits on the anchor centre.
                        translationY = ((1f - shown) - (1f - scale)) * placeable.height / 2f
                        alpha = shown
                    }
                }
            },
            onClick = onClick,
            onEdit = onEdit,
            onDrag = onDockDrag,
            // Only seated on the dock: on (or growing into) the page the character moves nothing.
            dragEnabled = { pageWeight() <= 0f },
            empty = {},
        )
    }
}

/** Resolves the seat's rect from the anchors; keeps the last one for the frames between anchors. */
@Stable
private class SeatPlacement(private val anchors: CompanionSeatAnchors, private val glide: MorphGlide) {
    /** The overlay's top-left in the window; anchors are reported in window coordinates. */
    var origin: Offset by mutableStateOf(Offset.Zero)
    var animate: Boolean = true

    /** Hands the character off from where the seat stood (window px) when the docked spot changes hands at rest. */
    var handOff: (Rect) -> Unit = {}
    private var last: Rect? = null

    fun rect(pageWeight: Float): Rect {
        // Where the page hides the character there is nowhere to travel to: it comes and goes at its docked spot.
        val weight = pageWeight.coerceIn(0f, 1f) * anchors.pageShown
        val page = anchors.page?.rect
        val duringMorph = page != null && pageWeight > 0f
        val travels = !duringMorph || anchors.pageShown > 0f
        val docked = anchors.docked?.let { glide.shown(it, last, animate && travels, duringMorph, handOff) }
        val next = when {
            docked != null && page != null -> lerp(docked, page, weight)
            else -> docked ?: page ?: last ?: Rect.Zero
        }
        last = next
        return next
    }
}

/**
 * The docked spot changing hands. At rest (the dock folding to its bar, or opening again) the seat
 * goes straight to the new spot and the character is handed off (`handOff`). Only
 * while the chat is moving to or from canvas mode does the docked end glide from where the seat
 * stood: the panel coming back on the way to the canvas is a new spot, and the morph's move to it
 * is the canvas-mode move, kept exactly as it was. It holds still from the moment the change is
 * seen until the glide starts, so no frame shows it at the far end.
 */
@Stable
private class MorphGlide {
    val progress = Animatable(1f)
    var from: Rect = Rect.Zero

    /** A glide is due; [progress] has not been reset for it yet. */
    var pending: Boolean = false

    /** A glide is running; a change of hands at rest ends it. */
    var gliding: Boolean = false

    /** Bumped for every glide; the effect runs the latest. */
    var glides: Int by mutableIntStateOf(0)
    private var owner: CompanionAnchorOwner? = null

    /**
     * Where the docked end stands now for [anchor]. [last] is where the seat stood, [animate] is
     * off under reduced motion (the seat then just jumps), and [duringMorph] says whether a change
     * of hands is part of the chat's move to or from canvas mode.
     */
    fun shown(anchor: CompanionSeatAnchors.Anchor, last: Rect?, animate: Boolean, duringMorph: Boolean, handOff: (Rect) -> Unit): Rect {
        val previous = owner
        owner = anchor.owner
        if (animate && changedHands(previous, anchor.owner) && last != null) {
            if (duringMorph) {
                from = last
                pending = true
                gliding = true
                glides++
            } else {
                pending = false
                gliding = false
                handOff(last)
            }
        }
        if (pending) return from
        val t = progress.value
        return if (!gliding || t >= 1f) anchor.rect else lerp(from, anchor.rect, t)
    }

    /** The anchor moved from one owner to another (not merely appeared). */
    private fun changedHands(previous: CompanionAnchorOwner?, next: CompanionAnchorOwner?): Boolean {
        return previous != null && previous !== next
    }
}

@Composable
private fun rememberMorphGlide(): MorphGlide {
    val glide = remember { MorphGlide() }
    LaunchedEffect(glide) {
        snapshotFlow { glide.glides }.filter { it > 0 }.collectLatest {
            glide.progress.snapTo(0f)
            glide.pending = false
            // The body's travel spring, as the canvas-mode move has always used.
            glide.progress.animateTo(1f, spring(dampingRatio = GLIDE_TUNE.travelDamping, stiffness = GLIDE_TUNE.travelStiffness))
            glide.gliding = false
        }
    }
    return glide
}

private val GLIDE_TUNE = MascotBodyTune()
