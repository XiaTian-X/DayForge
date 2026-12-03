package com.dayforge.domain.service

import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.data.local.PhysicalDatabaseEpochFixture
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.model.CheckFactChange
import com.dayforge.data.model.CheckInResult
import com.dayforge.data.model.HabitSchedule
import com.dayforge.data.model.HabitType
import com.dayforge.widget.IsolatedWidgetRefreshRule
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class CompanionCheckFactPhysicalTest {
    @get:Rule(order = 0) val widgets = IsolatedWidgetRefreshRule()
    @get:Rule(order = 1) val epochs = PhysicalDatabaseEpochFixture()
    @get:Rule(order = 2) val hilt = HiltAndroidRule(this)

    @Test(timeout = 150_000) fun originalAdditionAndRemovalAreDistinctEvenWhenTodayStaysComplete() = runBlocking {
        hilt.inject()
        epochs.connect()
        epochs.login()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val habit = HabitEntity(id = 871, name = "Check fact", habitType = HabitType.CHECK_IN,
            iconResId = 1, colorHex = "#123456", schedule = HabitSchedule.Daily, uuid = UUID.randomUUID().toString())
        epochs.current { graph -> graph.database.withTransaction {
            graph.database.openHelper.writableDatabase.execSQL("UPDATE sync_control SET suppressOutbox=1 WHERE id=1")
            assertEquals(habit.id, graph.habitDao.insert(habit))
            graph.database.openHelper.writableDatabase.execSQL("UPDATE sync_control SET suppressOutbox=0 WHERE id=1")
        } }
        val selection = epochs.habitSelection(habit.id)
        epochs.host.withSourceGraph(selection.publication) { graph ->
            val coordinator = HabitCompletionCoordinator(context, graph.checkInService, graph.habitRepository, graph.metricRepository)
            val observed = mutableListOf<CheckFactChange>()
            val added = graph.checkInService.toggleCheckIn(context, habit.id, habit.uuid, captureChange = true,
                onlyIfIncomplete = true, onLocalCheck = { observed.add(it) }) as CheckInResult.Success
            assertEquals(CheckFactChange.Kind.ADDED, added.checkChange?.kind)
            assertEquals(listOf(added.checkChange), observed)
            val first = requireNotNull(added.checkChange?.factId)
            val second = graph.habitRepository.logCompletion(context, habit.id, 1, expectedHabitUuid = habit.uuid)
            assertNotEquals(first, second)
            val existing = graph.database.completionDao().getAllCompletionsOnce()
            val queued = graph.database.syncOutboxDao().getAll()
            try {
                coordinator.checkIn(habit.id, true, captureChange = true, onlyIfIncomplete = true,
                    onLocalCheck = { observed.add(it) }) { habit }
                fail("An out-of-date add must not remove either original completion")
            } catch (expected: CheckAlreadyRecorded) {
                assertEquals("CHECK_ALREADY_RECORDED", expected.message)
            }
            assertEquals(listOf(added.checkChange), observed)
            assertEquals(existing, graph.database.completionDao().getAllCompletionsOnce())
            assertEquals(queued, graph.database.syncOutboxDao().getAll())
            // A caller that actually requested a toggle can still undo today's latest completion.
            val undone = graph.checkInService.toggleCheckIn(context, habit.id, habit.uuid, captureChange = true,
                onLocalCheck = { observed.add(it) }) as CheckInResult.Success
            assertTrue(undone.completed)
            assertEquals(CheckFactChange(CheckFactChange.Kind.REMOVED, second), undone.checkChange)
            assertEquals(listOf(added.checkChange, undone.checkChange), observed)
            assertNotNull(graph.database.completionDao().getCompletionById(first))
            assertNull(graph.database.completionDao().getCompletionById(second))
            val before = graph.database.syncOutboxDao().getAll()
            val gone = graph.habitRepository.applyCheckChange(context, habit, null, null, second)
            assertEquals(CheckFactChange(CheckFactChange.Kind.NO_CHANGE, null), gone)
            assertEquals(before, graph.database.syncOutboxDao().getAll())
            assertEquals(listOf(first), graph.database.completionDao().getAllCompletionsOnce().map { it.id })

            // A rendered "completed" button still names first, even after a later addition.
            val later = graph.habitRepository.logCompletion(context, habit.id, 1, expectedHabitUuid = habit.uuid)
            assertEquals(CheckFactChange(CheckFactChange.Kind.REMOVED, first), coordinator.undoCheck(habit, first, null))
            assertEquals(listOf(later), graph.database.completionDao().getAllCompletionsOnce().map { it.id })
            val pending = graph.database.syncOutboxDao().getAll()
            assertEquals(CheckFactChange(CheckFactChange.Kind.NO_CHANGE, null), coordinator.undoCheck(habit, first, null))
            assertEquals(pending, graph.database.syncOutboxDao().getAll())
            assertEquals(listOf(later), graph.database.completionDao().getAllCompletionsOnce().map { it.id })
        }
    }
}
