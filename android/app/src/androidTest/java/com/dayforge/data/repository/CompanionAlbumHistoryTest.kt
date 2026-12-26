package com.dayforge.data.repository

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.model.FailMode
import com.dayforge.data.model.HabitSchedule
import com.dayforge.data.model.HabitType
import com.dayforge.domain.model.IconReference
import com.dayforge.domain.model.ObjectAppearance
import com.dayforge.domain.model.initialChallengeRoundHead
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CompanionAlbumHistoryTest : NextObjectEditorFixture() {
    private suspend fun createCounter(): Long {
        startFixtureRounds()
        return creatingHabits().createHabit("Water", "", HabitType.COUNTING, 0, "#123456",
            HabitSchedule.Daily, targetValue = 8, targetCycles = 1, failMode = FailMode.LOOSE,
            appearance = ObjectAppearance(IconReference.Role("habit.custom"), "#123456", "object"),
            completionPolicy = "recurring", creationAuthority = creator.capture())
    }

    private suspend fun view(id: Long) =
        WidgetFactReader(db, tokens, sessions, preferences, CountHistoryReader(db, tokens, sessions))
            .read(requireNotNull(db.habitDao().getVisibleHabitById(id)))

    private fun album() = CompanionAlbumRepository(db, tokens, sessions)

    @Test fun plainMetricNoteCannotCreateAnUnverifiedMemoryBeforeRoundsAreAvailable() = runBlocking<Unit> {
        val note = "companion_confirmation"
        val repo = editingMetrics()
        val authority = requireNotNull(repo.getMetricForEditing(metric.id).authority)
        assertNull(authority.rounds)
        val id = repo.recordValue(metric.id, 21.125, note, millis, authority, metric.uuid)
        val log = requireNotNull(db.metricLogDao().getById(id))
        assertEquals(note, log.note)
        val queued = db.syncOutboxDao().getEntityIntents("metric_log", log.uuid).single()
        val origin = originalIntent(queued)
        assertNull(roundOperationIntent(origin.intentJson))
        assertTrue(origin.intentJson.contains("\"$note\""))
        assertNull(db.nextStructuralCausalDao().dependency(queued.operationId))
        assertEquals(CompanionAlbum(emptyList(), false), album().read(local()))
        assertEquals(origin, originalIntent(queued))
        assertEquals(queued, db.syncOutboxDao().getById(queued.id))
    }

    @Test fun nineEightSevenEightKeepsThenCorrectsAndRestoresOneExperienceUnderTheOriginalRule() = runBlocking<Unit> {
        val id = createCounter()
        val repo = creatingHabits()
        val session = access().session
        val reader = album()
        reader.changes.first()
        repo.logCompletion(app, id, 7)
        val eighth = repo.logCompletion(app, id)
        val ninth = repo.logCompletion(app, id)
        val snapshot = view(id)
        val goal = CompanionMemory(initialChallengeRoundHead(snapshot.habit.uuid), "Water", 1, 1, 1, true)
        assertTrue(reader.read(session).entries.isEmpty())
        repo.applyWidgetGoal(app, snapshot.claim, complete = true)
        val confirmed = CompanionAlbum(listOf(goal), incomplete = false)
        assertEquals(confirmed, reader.read(session))
        repo.undoCompletion(app, ninth)
        assertEquals(8L, view(id).count!!.todayQuantity)
        assertEquals(confirmed, reader.read(session))
        repo.undoCompletion(app, eighth)
        assertEquals(7L, view(id).count!!.todayQuantity)
        assertEquals(CompanionAlbum(listOf(goal.copy(days = 0, qualified = false)), false), reader.read(session))
        repo.logCompletion(app, id)
        assertEquals(8L, view(id).count!!.todayQuantity)
        assertEquals(confirmed, reader.read(session))
        storage.reopen()
        assertEquals(confirmed, album().read(session))
    }

    @Test fun editsCannotRetitleOrRepriceTheOldRoundAndTheCurrentAccountHasToRemainReadable() = runBlocking<Unit> {
        val activity = createCounter()
        val repo = creatingHabits()
        repo.logCompletion(app, activity, 8)
        repo.applyWidgetGoal(app, view(activity).claim, complete = true)
        val session = access().session
        val original = album().read(session)
        assertTrue(original.entries.single().qualified)
        val source = editor.habit(activity)
        repo.updateHabit(requireNotNull(source.value).copy(name = "Tea", targetValue = 12, targetCycles = 7),
            editAuthority = source.authority)
        assertEquals("Tea", view(activity).habit.name)
        assertEquals(original, album().read(session))
        register(permissions = setOf("sync.read"), revision = 2)
        assertEquals(original, album().read(session))
        register(permissions = setOf("facts.append"), revision = 3)
        rejected { album().read(session) }
        register(revision = 4)
        storage.reopen()
        assertEquals(original, album().read(session))
    }
}
