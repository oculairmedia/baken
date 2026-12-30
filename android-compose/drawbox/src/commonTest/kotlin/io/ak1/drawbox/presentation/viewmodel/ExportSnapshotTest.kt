package io.ak1.drawbox.presentation.viewmodel

import androidx.compose.ui.graphics.Color
import io.ak1.drawbox.domain.model.DrawingSerializer
import io.ak1.drawbox.domain.model.Event
import io.ak1.drawbox.domain.usecase.UseCase
import io.ak1.drawbox.presentation.reducer.Reducer
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class ExportSnapshotTest {
    @Test
    fun queuedExportKeepsOriginalColour() = runTest {
        val controller = DrawBoxController(Reducer(UseCase()))
        controller.exportBackground = Color.Green
        val result = async(start = CoroutineStart.UNDISPATCHED) { controller.events.first() as Event.JsonExported }
        val worker = StandardTestDispatcher(testScheduler)
        launch(start = CoroutineStart.UNDISPATCHED) { controller.exportJsonOn(worker) }
        controller.exportBackground = Color.White
        assertEquals(Color.Green, DrawingSerializer.deserialize(result.await().json).bgColor)
    }
}
