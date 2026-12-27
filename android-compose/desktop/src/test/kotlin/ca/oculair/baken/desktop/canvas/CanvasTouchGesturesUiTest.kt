@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class, androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.desktop.canvas

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.scene.ComposeScenePointer
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.runDesktopComposeUiTest
import ca.oculair.baken.data.canvas.CanvasCreateOptions
import ca.oculair.baken.data.canvas.CanvasDocumentFrame
import ca.oculair.baken.data.canvas.CanvasOp
import ca.oculair.baken.data.canvas.CanvasSession
import ca.oculair.baken.data.canvas.InMemoryCanvasDocumentStore
import ca.oculair.baken.data.canvas.plugin.CanvasPluginElement
import ca.oculair.baken.data.canvas.plugin.CanvasPluginFallback
import ca.oculair.baken.data.model.CanvasNoteId
import ca.oculair.baken.ui.canvas.CanvasLayout
import ca.oculair.baken.ui.canvas.CanvasWorkspace
import io.ak1.drawbox.domain.model.Element
import io.ak1.drawbox.domain.model.Intent
import io.ak1.drawbox.domain.model.Mode
import io.ak1.drawbox.domain.model.ShapeType
import io.ak1.drawbox.domain.model.bounds
import io.ak1.drawbox.domain.usecase.UseCase
import io.ak1.drawbox.presentation.reducer.Reducer
import io.ak1.drawbox.presentation.viewmodel.DrawBoxController
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Finger gestures on the board, driven as real touch the way the desktop now delivers fingers.
 * Each is a behaviour someone relies on; these keep it from quietly going away.
 */
class CanvasTouchGesturesUiTest {

    private fun box(id: String, area: Rect) = Element.Shape(
        id = id,
        shapeType = ShapeType.RECTANGLE,
        points = listOf(area.topLeft, area.bottomRight),
        strokeColor = Color.Red,
        strokeWidth = 4f,
    )

    private fun ComposeUiTest.board(
        controller: DrawBoxController,
        desktop: Boolean,
        vararg shapes: Element.Shape,
    ): SemanticsNodeInteraction {
        setContent {
            CanvasWorkspace(
                controller = controller,
                layout = if (desktop) CanvasLayout.EXPANDED else CanvasLayout.COMPACT,
                longPressDrawsSelectionBox = desktop,
            )
        }
        mainClock.advanceTimeBy(1_000)
        waitForIdle()
        shapes.forEach { controller.onIntent(Intent.AddElement(it)) }
        controller.setMode(Mode.SELECT)
        controller.clearSelection()
        waitForIdle()
        return onNodeWithContentDescription("Canvas board")
    }

    private fun ComposeUiTest.settle() {
        mainClock.advanceTimeBy(1_000)
        waitForIdle()
    }

    @Test
    fun aDoubleTapOnOpenBoardEasesTheBoardInTwice() = runComposeUiTest {
        val controller = DrawBoxController(Reducer(UseCase()))
        val node = board(controller, desktop = true)
        val before = controller.state.value.viewport.scale
        node.performTouchInput { doubleClick(Offset(300f, 300f)) }
        settle()
        assertEquals(before * 2f, controller.state.value.viewport.scale, 0.01f)
    }

    @Test
    fun aDoubleTapOnAShapeLeavesTheZoomForItsText() = runComposeUiTest {
        val controller = DrawBoxController(Reducer(UseCase()))
        val node = board(controller, desktop = true, box("a", Rect(200f, 200f, 400f, 400f)))
        val before = controller.state.value.viewport.scale
        node.performTouchInput { doubleClick(Offset(300f, 300f)) }
        settle()
        assertEquals(before, controller.state.value.viewport.scale, 0.001f)
    }

    @Test
    fun aLongPressOnAnElementAddsItToTheSelection() = runComposeUiTest {
        val controller = DrawBoxController(Reducer(UseCase()))
        val node = board(controller, desktop = true, box("a", Rect(100f, 100f, 200f, 200f)), box("b", Rect(300f, 100f, 400f, 200f)))
        controller.selectIds(setOf("a"))
        waitForIdle()
        node.performTouchInput { longClick(Offset(350f, 150f)) }
        settle()
        assertEquals(setOf("a", "b"), controller.state.value.selectedIds)
    }

    @Test
    fun aLongPressOnAnElementAddsToTheSelectionOnAPhoneToo() = runComposeUiTest {
        val controller = DrawBoxController(Reducer(UseCase()))
        val node = board(controller, desktop = false, box("a", Rect(100f, 100f, 200f, 200f)), box("b", Rect(300f, 100f, 400f, 200f)))
        controller.selectIds(setOf("a"))
        waitForIdle()
        node.performTouchInput { longClick(Offset(350f, 150f)) }
        settle()
        assertEquals(setOf("a", "b"), controller.state.value.selectedIds)
    }

    @Test
    fun onTheDesktopALongPressThenDragOnOpenBoardSelectsWhatTheBoxCovers() = runComposeUiTest {
        val controller = DrawBoxController(Reducer(UseCase()))
        val node = board(
            controller,
            desktop = true,
            box("a", Rect(100f, 100f, 200f, 200f)),
            box("b", Rect(300f, 100f, 400f, 200f)),
            box("far", Rect(700f, 700f, 760f, 760f)),
        )
        node.performTouchInput {
            down(Offset(60f, 60f))
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
            moveTo(Offset(250f, 150f))
            moveTo(Offset(450f, 250f))
            up()
        }
        settle()
        assertEquals(setOf("a", "b"), controller.state.value.selectedIds)
        assertNull(controller.state.value.marqueeRect, "the box goes once it has selected")
    }

    @Test
    fun onAPhoneALongPressOnOpenBoardDoesNotDrawABox() = runComposeUiTest {
        val controller = DrawBoxController(Reducer(UseCase()))
        val node = board(controller, desktop = false, box("a", Rect(100f, 100f, 200f, 200f)))
        node.performTouchInput {
            down(Offset(60f, 60f))
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
            moveTo(Offset(250f, 250f))
            up()
        }
        settle()
        assertTrue(controller.state.value.selectedIds.isEmpty(), "the phone's long press opens its menu instead")
    }

    private enum class Target { SHAPE, IMAGE, TEXT, NOTE, PLUGIN }

    private val area = Rect(200f, 200f, 440f, 380f)

    private fun Target.session(): CanvasSession? = runBlocking {
        if (this@session != Target.NOTE && this@session != Target.PLUGIN) return@runBlocking null
        val session = CanvasSession.create(
            store = InMemoryCanvasDocumentStore(), options = CanvasCreateOptions(title = "Test", initialSceneJson = ""),
        )
        val frame = CanvasDocumentFrame(area.left, area.top, area.width, area.height)
        if (this@session == Target.NOTE) {
            session.setDocument(CanvasNoteId("note"), "{}", frame = frame)
        } else {
            val card = CanvasPluginElement(
                id = "widget", type = "ext:letta.example/widget", frame = frame, fallback = CanvasPluginFallback("Test"),
            )
            val place = CanvasOp.SetPluginElementOp(
                opId = "", actorId = CanvasSession.LOCAL_USER_ACTOR_ID, lamport = 0L,
                elementId = card.id, elementType = card.type, frame = frame, v = card.v,
                props = card.props, fallback = card.fallback, owner = card.owner,
            )
            session.applyLocalStamped(listOf(place))
        }
        session
    }

    private fun DesktopComposeUiTest.dragTarget(target: Target, type: PointerType) {
        val controller = DrawBoxController(Reducer(UseCase()))
        val session = target.session()
        setContent { CanvasWorkspace(controller = controller, session = session, layout = CanvasLayout.EXPANDED) }
        settle()
        dragElement(target)?.let { controller.onIntent(Intent.AddElement(it)) }
        controller.setMode(Mode.SELECT)
        controller.clearSelection()
        settle()
        val origin = onNodeWithContentDescription("Canvas board").fetchSemanticsNode().boundsInRoot.topLeft
        val world = target.dragPoint(controller, session)
        val gesture = TargetDrag(this, type) { origin + controller.state.value.viewport.worldToScreen(world) }
        val left = { target.left(controller, session) }
        val before = left()
        if (type == PointerType.Touch) verifyTouchPan(controller, gesture, left)
        verifyTargetMove(controller, gesture, left, before)
        if (type != PointerType.Touch) {
            val moved = left()
            gesture.drag()
            settle()
            assertTrue(left() > moved)
        }
    }

    private fun dragElement(target: Target): Element? = when (target) {
        Target.SHAPE -> box("a", area)
        Target.IMAGE -> Element.Image(
            id = "a", bytes = byteArrayOf(), intrinsicSize = area.size, points = listOf(area.topLeft, area.bottomRight),
        )
        Target.TEXT -> Element.Text(
            id = "a", text = "Test", fontSize = 24f, color = Color.Black, topLeft = area.topLeft,
            wrapWidth = area.width, measuredHeight = area.height,
        )
        else -> null
    }

    private fun Target.left(controller: DrawBoxController, session: CanvasSession?): Float = when (this) {
        Target.NOTE -> requireNotNull(session?.documents()?.single()?.frame).x
        Target.PLUGIN -> requireNotNull(session?.pluginElements()?.single()?.frame).x
        else -> controller.state.value.elements.single().bounds().left
    }

    private fun Target.dragPoint(controller: DrawBoxController, session: CanvasSession?): Offset = when (this) {
        Target.NOTE -> requireNotNull(session?.documents()?.single()?.frame).handle()
        Target.PLUGIN -> requireNotNull(session?.pluginElements()?.single()?.frame).handle()
        else -> controller.state.value.elements.single().bounds().center
    }

    private fun CanvasDocumentFrame.handle() = Offset(x + 80f, y + 14f)

    private class TargetDrag(
        private val test: DesktopComposeUiTest,
        private val type: PointerType,
        private val point: () -> Offset,
    ) {
        private var time = 1000L

        private fun send(event: PointerEventType, at: Offset) {
            time += 16L
            test.scene.sendPointerEvent(event, at, type = type, timeMillis = time)
        }

        fun drag() {
            val start = point()
            send(PointerEventType.Press, start)
            for (i in 1..5) send(PointerEventType.Move, start + Offset(i * 12f, 0f))
            send(PointerEventType.Release, start + Offset(60f, 0f))
        }

        fun tap() {
            val start = point()
            send(PointerEventType.Press, start)
            send(PointerEventType.Move, start + Offset(1f, 0f))
            send(PointerEventType.Release, start + Offset(1f, 0f))
        }
    }

    private fun DesktopComposeUiTest.verifyTouchPan(controller: DrawBoxController, gesture: TargetDrag, left: () -> Float) {
        val before = left()
        val viewport = controller.state.value.viewport
        gesture.drag()
        val release = controller.state.value.viewport.offset.x
        assertTrue(release > viewport.offset.x)
        settle()
        assertTrue(controller.state.value.viewport.offset.x > release)
        assertEquals(before, left())
        assertTrue(controller.state.value.selectedIds.isEmpty())
        gesture.tap()
        settle()
    }

    private fun DesktopComposeUiTest.verifyTargetMove(
        controller: DrawBoxController,
        gesture: TargetDrag,
        left: () -> Float,
        before: Float,
    ) {
        val selectedView = controller.state.value.viewport
        gesture.drag()
        settle()
        assertTrue(left() > before)
        assertEquals(selectedView, controller.state.value.viewport)
    }

    @Test
    fun dragShapeWithTouch() = runDesktopComposeUiTest(width = 1400, height = 800) {
        dragTarget(Target.SHAPE, PointerType.Touch)
    }

    @Test
    fun dragShapeWithMouse() = runDesktopComposeUiTest(width = 1400, height = 800) {
        dragTarget(Target.SHAPE, PointerType.Mouse)
    }

    @Test
    fun dragShapeWithStylus() = runDesktopComposeUiTest(width = 1400, height = 800) {
        dragTarget(Target.SHAPE, PointerType.Stylus)
    }

    @Test
    fun dragImageWithTouch() = runDesktopComposeUiTest(width = 1400, height = 800) {
        dragTarget(Target.IMAGE, PointerType.Touch)
    }

    @Test
    fun dragImageWithMouse() = runDesktopComposeUiTest(width = 1400, height = 800) {
        dragTarget(Target.IMAGE, PointerType.Mouse)
    }

    @Test
    fun dragImageWithStylus() = runDesktopComposeUiTest(width = 1400, height = 800) {
        dragTarget(Target.IMAGE, PointerType.Stylus)
    }

    @Test
    fun dragTextWithTouch() = runDesktopComposeUiTest(width = 1400, height = 800) {
        dragTarget(Target.TEXT, PointerType.Touch)
    }

    @Test
    fun dragTextWithMouse() = runDesktopComposeUiTest(width = 1400, height = 800) {
        dragTarget(Target.TEXT, PointerType.Mouse)
    }

    @Test
    fun dragTextWithStylus() = runDesktopComposeUiTest(width = 1400, height = 800) {
        dragTarget(Target.TEXT, PointerType.Stylus)
    }

    @Test
    fun dragNoteWithTouch() = runDesktopComposeUiTest(width = 1400, height = 800) {
        dragTarget(Target.NOTE, PointerType.Touch)
    }

    @Test
    fun dragNoteWithMouse() = runDesktopComposeUiTest(width = 1400, height = 800) {
        dragTarget(Target.NOTE, PointerType.Mouse)
    }

    @Test
    fun dragNoteWithStylus() = runDesktopComposeUiTest(width = 1400, height = 800) {
        dragTarget(Target.NOTE, PointerType.Stylus)
    }

    @Test
    fun dragPluginWithTouch() = runDesktopComposeUiTest(width = 1400, height = 800) {
        dragTarget(Target.PLUGIN, PointerType.Touch)
    }

    @Test
    fun dragPluginWithMouse() = runDesktopComposeUiTest(width = 1400, height = 800) {
        dragTarget(Target.PLUGIN, PointerType.Mouse)
    }

    @Test
    fun dragPluginWithStylus() = runDesktopComposeUiTest(width = 1400, height = 800) {
        dragTarget(Target.PLUGIN, PointerType.Stylus)
    }

    @Test
    fun pressingNoteStopsShapeFling() = runDesktopComposeUiTest(width = 1400, height = 800) {
        verifyCardStopsShapeFling(Target.NOTE)
    }

    @Test
    fun pressingPluginStopsShapeFling() = runDesktopComposeUiTest(width = 1400, height = 800) {
        verifyCardStopsShapeFling(Target.PLUGIN)
    }

    private fun DesktopComposeUiTest.verifyCardStopsShapeFling(target: Target) {
        val controller = DrawBoxController(Reducer(UseCase()))
        val session = target.session()
        setContent { CanvasWorkspace(controller = controller, session = session, layout = CanvasLayout.EXPANDED) }
        settle()
        val shapeArea = Rect(500f, 200f, 640f, 380f)
        controller.onIntent(Intent.AddElement(box("flick", shapeArea)))
        controller.setMode(Mode.SELECT)
        controller.clearSelection()
        settle()
        val origin = onNodeWithContentDescription("Canvas board").fetchSemanticsNode().boundsInRoot.topLeft
        mainClock.autoAdvance = false
        TargetDrag(this, PointerType.Touch) {
            origin + controller.state.value.viewport.worldToScreen(shapeArea.center)
        }.drag()
        val released = controller.state.value.viewport.offset.x
        mainClock.advanceTimeBy(64L)
        assertTrue(controller.state.value.viewport.offset.x > released)

        val beforePress = controller.state.value.viewport
        val card = origin + beforePress.worldToScreen(target.dragPoint(controller, session))
        scene.sendPointerEvent(PointerEventType.Press, card, type = PointerType.Touch, timeMillis = 1200L)
        mainClock.advanceTimeBy(96L)
        assertEquals(beforePress, controller.state.value.viewport)
        scene.sendPointerEvent(PointerEventType.Release, card, type = PointerType.Touch, timeMillis = 1296L)
    }

    @Test
    fun releasingTemporaryPanDoesNotJump() = runDesktopComposeUiTest(width = 1000, height = 800) {
        val controller = DrawBoxController(Reducer(UseCase()))
        val origin = board(controller, true).fetchSemanticsNode().boundsInRoot.topLeft
        fun send(event: PointerEventType, x: Float, time: Long) {
            scene.sendPointerEvent(event, origin + Offset(x, 200f), type = PointerType.Mouse, timeMillis = time)
        }
        controller.onIntent(Intent.SetTempPan(true))
        waitForIdle()
        send(PointerEventType.Press, 200f, 1000L)
        send(PointerEventType.Move, 250f, 1016L)
        send(PointerEventType.Move, 270f, 1032L)
        val before = controller.state.value.viewport.offset
        assertTrue(before.x > 0f)
        controller.onIntent(Intent.SetTempPan(false))
        waitForIdle()
        send(PointerEventType.Move, 282f, 1048L)
        assertEquals(before + Offset(12f, 0f), controller.state.value.viewport.offset)
        send(PointerEventType.Release, 282f, 1064L)
    }

    @Test
    fun replacingPinchFingerDoesNotMoveBoard() = runComposeUiTest {
        val controller = DrawBoxController(Reducer(UseCase()))
        val node = board(controller, true)
        node.performTouchInput {
            down(0, Offset(150f, 160f))
            down(1, Offset(250f, 160f))
            down(2, Offset(400f, 260f))
        }
        val before = controller.state.value.viewport
        node.performTouchInput { up(0) }
        assertEquals(before, controller.state.value.viewport)
        node.performTouchInput {
            updatePointerTo(1, Offset(270f, 160f))
            updatePointerTo(2, Offset(420f, 260f))
            move()
        }
        assertEquals(before.offset + Offset(20f, 0f), controller.state.value.viewport.offset)
        node.performTouchInput {
            up(1)
            up(2)
        }
    }

    @Test
    fun twoFingersNavigateOverSelectedShapeThenOneCanResize() = runComposeUiTest {
        val controller = DrawBoxController(Reducer(UseCase()))
        val node = board(controller, true, box("a", area))
        controller.selectIds(setOf("a"))
        waitForIdle()
        node.performTouchInput {
            down(0, area.center)
            down(1, area.centerRight)
            updatePointerTo(0, area.center + Offset(40f, 0f))
            updatePointerTo(1, area.centerRight + Offset(60f, 0f))
            move()
            // Stop before lifting: a fling would carry the resize handle off screen.
            advanceEventTime(100L)
            up(1)
            up(0)
        }
        settle()
        assertEquals(area, controller.state.value.elements.single().bounds())
        assertEquals(setOf("a"), controller.state.value.selectedIds)
        val viewport = controller.state.value.viewport
        assertTrue(viewport.scale > 1f)
        node.performTouchInput {
            val corner = viewport.worldToScreen(area.bottomRight)
            down(corner)
            moveTo(corner + Offset(40f, 40f))
            moveTo(corner + Offset(60f, 60f))
            up()
        }
        settle()
        assertTrue(controller.state.value.elements.single().bounds().width > area.width)
    }

    @Test
    fun stylusKeepsStrokeWhenFingersLand() = runDesktopComposeUiTest(width = 1000, height = 800) {
        mixedStroke(penFirst = true)
    }

    @Test
    fun stylusTakesOverFromRestingFingers() = runDesktopComposeUiTest(width = 1000, height = 800) {
        mixedStroke(penFirst = false)
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun DesktopComposeUiTest.mixedStroke(penFirst: Boolean) {
        val controller = DrawBoxController(Reducer(UseCase()))
        val origin = board(controller, true).fetchSemanticsNode().boundsInRoot.topLeft
        controller.setMode(Mode.PEN)
        waitForIdle()
        val viewport = controller.state.value.viewport
        val pointers = mutableMapOf<Long, ComposeScenePointer>()
        var time = 1000L
        fun send(id: Long, type: PointerEventType, point: Offset) {
            val tool = if (id == 1L) PointerType.Stylus else PointerType.Touch
            val down = type != PointerEventType.Release
            pointers[id] = ComposeScenePointer(PointerId(id), origin + point, down, tool)
            time += 16L
            val buttons = PointerButtons(isPrimaryPressed = down || pointers.size > 1)
            scene.sendPointerEvent(type, pointers.values.toList(), buttons, timeMillis = time)
            if (!down) pointers.remove(id)
        }
        fun fingers() {
            send(2, PointerEventType.Press, Offset(400f, 400f))
            send(3, PointerEventType.Press, Offset(600f, 400f))
        }
        val start = Offset(200f, 200f)
        val end = Offset(350f, 200f)
        if (!penFirst) fingers()
        send(1, PointerEventType.Press, start)
        send(1, PointerEventType.Move, Offset(250f, 200f))
        if (penFirst) fingers()
        send(2, PointerEventType.Move, Offset(410f, 430f))
        send(3, PointerEventType.Move, Offset(700f, 480f))
        send(1, PointerEventType.Move, Offset(320f, 200f))
        send(1, PointerEventType.Release, end)
        send(2, PointerEventType.Move, Offset(450f, 450f))
        send(2, PointerEventType.Release, Offset(450f, 450f))
        send(3, PointerEventType.Release, Offset(700f, 480f))
        settle()
        val state = controller.state.value
        assertEquals(viewport, state.viewport)
        assertTrue(state.selectedIds.isEmpty())
        val path = state.elements.single() as Element.Path
        assertEquals(viewport.screenToWorld(start), path.samples.first().position)
        assertEquals(viewport.screenToWorld(end), path.samples.last().position)
        assertTrue(path.samples.all { it.position.y == viewport.screenToWorld(start).y })
    }

    @Test
    @OptIn(ExperimentalComposeUiApi::class)
    fun eraserWithRestingHandDoesNotNavigateOrPick() = runDesktopComposeUiTest(width = 1000, height = 800) {
        val controller = DrawBoxController(Reducer(UseCase()))
        val node = board(controller, true, box("a", area))
        val origin = node.fetchSemanticsNode().boundsInRoot.topLeft
        val viewport = controller.state.value.viewport
        val nib = ComposeScenePointer(PointerId(1), origin + Offset(170f, 150f), true, PointerType.Eraser)
        val hand = ComposeScenePointer(PointerId(2), origin + area.center, true, PointerType.Touch)
        val finger = ComposeScenePointer(PointerId(3), origin + Offset(600f, 300f), true, PointerType.Touch)
        val moved = ComposeScenePointer(PointerId(3), origin + Offset(700f, 400f), true, PointerType.Touch)
        val buttons = PointerButtons(isPrimaryPressed = true)
        scene.sendPointerEvent(PointerEventType.Press, listOf(nib), buttons)
        scene.sendPointerEvent(PointerEventType.Press, listOf(nib, hand), buttons)
        scene.sendPointerEvent(PointerEventType.Press, listOf(nib, hand, finger), buttons)
        scene.sendPointerEvent(PointerEventType.Move, listOf(nib, hand, moved), buttons)
        val lifted = listOf(
            ComposeScenePointer(PointerId(1), origin + Offset(170f, 150f), false, PointerType.Eraser),
            ComposeScenePointer(PointerId(2), origin + area.center, false, PointerType.Touch),
            ComposeScenePointer(PointerId(3), origin + Offset(700f, 400f), false, PointerType.Touch),
        )
        scene.sendPointerEvent(PointerEventType.Release, lifted, PointerButtons(isPrimaryPressed = false))
        settle()
        assertEquals(viewport, controller.state.value.viewport)
        assertTrue(controller.state.value.selectedIds.isEmpty())
    }
}
