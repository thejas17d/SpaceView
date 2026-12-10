package com.spaceview.app.history

import com.spaceview.data.history.MeasurementKind
import com.spaceview.data.history.SavedMeasurement
import com.spaceview.engine.MeasureContext
import com.spaceview.engine.Measurement
import com.spaceview.engine.Quality
import com.spaceview.engine.UnitPreference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** RC2 shell audit item 8: History delete is undoable, commits exactly once, and a failed delete is reported. */
@OptIn(ExperimentalCoroutinesApi::class)
class HistoryViewModelTest {
    private val main = StandardTestDispatcher()

    /** The "database". */
    private val db = MutableStateFlow(listOf(row(1), row(2), row(3)))
    private val deleted = mutableListOf<Long>()
    private var failDeletes = false

    @Before fun setUp() = Dispatchers.setMain(main)

    @After fun tearDown() = Dispatchers.resetMain()

    private fun row(id: Long) = SavedMeasurement(
        id = id, kind = MeasurementKind.DISTANCE,
        primary = Measurement(1.0 + id, 0.002), secondary = null, area = null,
        quality = Quality.GOOD, context = MeasureContext.ROOM, calibrated = false,
        timestampMillis = id, label = null, thumbnailPath = null,
    )

    /** Runs [block] with a view model whose state has one collector, like the screen (WhileSubscribed). */
    private fun runVm(block: suspend TestScope.(HistoryViewModel) -> Unit) = runTest(main) {
        val vm = HistoryViewModel(
            historyFlow = db,
            unitsFlow = flowOf(UnitPreference.METRIC),
            deleteRow = { id ->
                if (failDeletes) {
                    false
                } else {
                    deleted += id
                    db.value = db.value.filterNot { it.id == id }
                    true
                }
            },
            commitScope = this,
        )
        // Not backgroundScope: advanceUntilIdle() would not wait for it.
        val collector = launch { vm.state.collect {} }
        advanceUntilIdle()
        try {
            block(vm)
        } finally {
            collector.cancel()
        }
    }

    private val HistoryViewModel.ids: List<Long> get() = state.value.rows.map { it.id }

    @Test
    fun `delete hides the row at once and offers Undo, the database is untouched`() = runVm { vm ->
        vm.delete(2)
        advanceUntilIdle()
        assertEquals(listOf(1L, 3L), vm.ids)
        assertEquals(2L, vm.state.value.undoableId)
        assertTrue(deleted.isEmpty())
    }

    @Test
    fun `Undo brings the row back untouched`() = runVm { vm ->
        vm.delete(2)
        vm.undo(2)
        advanceUntilIdle()
        assertEquals(listOf(1L, 2L, 3L), vm.ids)
        assertNull(vm.state.value.undoableId)
        assertTrue(deleted.isEmpty())
    }

    @Test
    fun `the snackbar ending without Undo deletes it, and the row never flashes back`() = runVm { vm ->
        vm.delete(2)
        vm.commit(2)
        advanceUntilIdle()
        assertEquals(listOf(2L), deleted)
        assertEquals(listOf(1L, 3L), vm.ids)
        vm.undo(2) // too late: ignored
        advanceUntilIdle()
        assertEquals(listOf(1L, 3L), vm.ids)
    }

    @Test
    fun `a second delete commits the first, one Undo at a time`() = runVm { vm ->
        vm.delete(1)
        vm.delete(3)
        advanceUntilIdle()
        assertEquals(listOf(1L), deleted)
        assertEquals(3L, vm.state.value.undoableId)
        assertEquals(listOf(2L), vm.ids)
        vm.commit(1) // the cancelled first snackbar reporting late: nothing more
        advanceUntilIdle()
        assertEquals(listOf(1L), deleted)
    }

    @Test
    fun `leaving the screen inside the Undo window still deletes`() = runVm { vm ->
        vm.delete(2)
        vm.commitPending() // what onCleared does
        advanceUntilIdle()
        assertEquals(listOf(2L), deleted)
        vm.commitPending()
        advanceUntilIdle()
        assertEquals("exactly once", listOf(2L), deleted)
    }

    @Test
    fun `a failed delete brings the row back and says so once`() = runVm { vm ->
        failDeletes = true
        vm.delete(2)
        vm.commit(2)
        advanceUntilIdle()
        assertEquals(listOf(1L, 2L, 3L), vm.ids)
        assertTrue(vm.state.value.deleteFailed)
        vm.messageShown()
        advanceUntilIdle()
        assertFalse(vm.state.value.deleteFailed)
    }
}
