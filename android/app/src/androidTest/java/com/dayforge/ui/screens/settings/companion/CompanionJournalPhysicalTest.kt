package com.dayforge.ui.screens.settings.companion

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.R
import com.dayforge.data.companion.*
import com.dayforge.data.local.PhysicalDatabaseEpochFixture
import com.dayforge.data.local.PreferencesManager
import com.dayforge.data.model.FailMode
import com.dayforge.data.model.HabitSchedule
import com.dayforge.data.model.HabitType
import com.dayforge.domain.model.IconReference
import com.dayforge.domain.model.ObjectAppearance
import com.dayforge.domain.service.ReplicaDisplayPermit
import com.dayforge.ui.companion.CompanionDisplayModel
import com.dayforge.widget.IsolatedWidgetRefreshRule
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import java.nio.file.Files
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The first library is OFF when the structural transaction commits. Nothing
 * from its UI (or any UI callback) can carry the result into the new library. */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class CompanionJournalPhysicalTest {
    @get:Rule(order = 0) val widgets = IsolatedWidgetRefreshRule()
    @get:Rule(order = 1) val epochs = PhysicalDatabaseEpochFixture()
    @get:Rule(order = 2) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 3) val compose = createEmptyComposeRule()
    @Inject lateinit var preferences: PreferencesManager
    private val app = InstrumentationRegistry.getInstrumentation().targetContext

    @Test(timeout = 150_000) fun accountJournalReadsOfflineConfirmationWithoutAnActiveCharacterAndRestoresOneChoice() =
        runBlocking<Unit> {
            hilt.inject()
            epochs.connect()
            epochs.prepareOfflineReplica(UUID.randomUUID().toString())
            val dir = Files.createTempDirectory(app.noBackupFilesDir.toPath(), "journal-").toFile()
            val models = ViewModelStore()
            val jobs = mutableListOf<Job>()
            var scenario: ActivityScenario<ComponentActivity>? = null
            fun library() = CompanionLibrary(dir, epochs.tokens, epochs.sessions, epochs.host) { _, _ ->
                error("A private album never opens a document")
            }
            try {
                val session = requireNotNull(epochs.tokens.localFactAccess()).session
                val original = library()
                val source = original.capture(session) { true }
                original.apply(source, 0, null, null, CompanionMode.OFF)
                val title = "Journal journey"
                val outbound = epochs.current { graph ->
                    val repo = graph.habitRepository
                    val id = repo.createHabit(title, "", HabitType.CHECK_IN, 0, "#123456", HabitSchedule.Daily,
                        targetCycles = 1, failMode = FailMode.LOOSE, completionPolicy = "recurring",
                        appearance = ObjectAppearance(IconReference.Role("habit.custom"), "#123456", "theme"),
                        creationAuthority = graph.nextObjectCreator.capture())
                    val capture = repo.prepareCompletion(id)
                    val habit = requireNotNull(graph.database.habitDao().getVisibleHabitById(id))
                    repo.logCompletion(app, id, authority = capture.edit.authority, expectedHabitUuid = habit.uuid)
                    val receipt = repo.readCompletionAfter(capture, true).followUp
                    assertTrue(graph.companionAlbum.read(session).entries.isEmpty())
                    repo.applyCompletionGoal(app, receipt, true)
                    graph.database.syncOutboxDao().getAll()
                }
                val fresh = library()
                val access = fresh.capture(session) { true }
                assertNull(fresh.leafChoice(access))
                assertEquals(CompanionMode.OFF, fresh.selection(access)?.mode)
                val permit = ReplicaDisplayPermit(1) { true }
                val settings = CompanionSettingsViewModel(fresh, epochs.tokens, preferences, epochs.host)
                val display = CompanionDisplayModel(epochs.tokens, fresh)
                withContext(Dispatchers.Main.immediate) {
                    models.put("settings", settings)
                    models.put("character", display)
                    jobs += requireNotNull(settings.viewModelScope.coroutineContext[Job])
                    jobs += requireNotNull(display.viewModelScope.coroutineContext[Job])
                    settings.enter(permit)
                }
                scenario = ActivityScenario.launch(ComponentActivity::class.java)
                scenario.onActivity { activity ->
                    activity.setContent {
                        MaterialTheme { CompanionSettingsPanel(settings, permit) {} }
                    }
                }
                fun tap(tag: String) {
                    compose.waitUntil(15_000) {
                        compose.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().size == 1
                    }
                    compose.onNodeWithTag(tag).performScrollTo().performClick()
                }
                tap("journal-toggle")
                tap("journal-equip")
                val header = app.getString(R.string.journal_round, title, 1L)
                compose.onNodeWithText(header).assertExists()
                val chosen = withTimeout(15_000) {
                    requireNotNull(fresh.memories).pages(access, false).first { it?.wearing() == true }
                }
                assertTrue(requireNotNull(chosen).album.entries.single().qualified)
                assertEquals(CompanionMode.OFF, fresh.selection(access)?.mode)
                val again = library()
                val renewed = again.capture(session) { true }
                val restored = withTimeout(15_000) {
                    requireNotNull(again.memories).pages(renewed, true).first { it?.wearing() == true }
                }
                assertEquals(chosen.choice, requireNotNull(restored).choice)
                val cat = CompanionCast().withActor(CompanionActor.CAT)
                val pick = fresh.apply(access, 1, null, null, CompanionMode.FULL, cast = cat)
                withTimeout(15_000) { display.display.first { it?.actor == CompanionActor.CAT && it.wearsLeaf() } }
                fresh.apply(access, pick.generation, null, null, CompanionMode.FULL)
                withTimeout(15_000) { display.display.first { it?.actor == CompanionActor.PANDA && it.wearsLeaf() } }
                tap("journal-equip")
                withTimeout(15_000) { display.display.first { it?.actor == CompanionActor.PANDA && !it.wearsLeaf() } }
                assertNull(fresh.leafChoice(access))
                compose.onNodeWithText(header).assertExists()
                assertEquals(outbound, epochs.current { it.database.syncOutboxDao().getAll() })
                withContext(Dispatchers.Main.immediate) { settings.leave() }
                compose.onNodeWithText(header).assertDoesNotExist()
                assertFalse(chosen.live())
            } finally {
                scenario?.close()
                withContext(Dispatchers.Main.immediate) { models.clear() }
                withTimeout(10_000) { jobs.joinAll() }
                assertTrue(dir.deleteRecursively())
            }
        }

    @Test(timeout = 150_000) fun lastQualifiedRoundControlsTheLeafAndMissingEvidenceDoesNotRemoveTheChoice() =
        runBlocking<Unit> {
            hilt.inject()
            epochs.connect()
            epochs.prepareOfflineReplica(UUID.randomUUID().toString())
            val dir = Files.createTempDirectory(app.noBackupFilesDir.toPath(), "journal-history-").toFile()
            try {
                val session = requireNotNull(epochs.tokens.localFactAccess()).session
                val library = CompanionLibrary(dir, epochs.tokens, epochs.sessions, epochs.host) { _, _ ->
                    error("No picker")
                }
                val access = library.capture(session) { true }
                val memories = requireNotNull(library.memories)
                suspend fun page() = withTimeout(15_000) {
                    requireNotNull(memories.pages(access, false).first { it != null })
                }
                suspend fun make(title: String) = epochs.current { graph ->
                    val repo = graph.habitRepository
                    val id = repo.createHabit(title, "", HabitType.COUNTING, 0, "#123456", HabitSchedule.Daily,
                        targetValue = 8, targetCycles = 1, failMode = FailMode.LOOSE, completionPolicy = "recurring",
                        appearance = ObjectAppearance(IconReference.Role("habit.custom"), "#123456", "theme"),
                        creationAuthority = graph.nextObjectCreator.capture())
                    val fact = repo.logCompletion(app, id, 8)
                    val row = requireNotNull(graph.database.habitDao().getVisibleHabitById(id))
                    val view = graph.widgetFactReader.read(row)
                    repo.applyWidgetGoal(app, view.claim, true)
                    id to requireNotNull(graph.database.completionDao().getCompletionById(fact))
                }
                val first = make("A")
                val second = make("B")
                val both = page()
                assertEquals(2, both.album.entries.count { it.qualified })
                memories.choose(both, true)
                val choice = requireNotNull(library.leafChoice(access))
                epochs.current { it.habitRepository.undoCompletion(app, first.second.id) }
                assertTrue(page().wearing())
                suspend fun hideOnlyEvidence(missing: Boolean) = epochs.current { graph ->
                    graph.database.withTransaction {
                        val sql = graph.database.openHelper.writableDatabase
                        sql.execSQL("UPDATE sync_control SET suppressOutbox=1 WHERE id=1")
                        if (missing) graph.database.completionDao().delete(second.second)
                        else graph.database.completionDao().insert(second.second)
                        sql.execSQL("UPDATE sync_control SET suppressOutbox=0 WHERE id=1")
                    }
                }
                hideOnlyEvidence(true)
                val unknown = page()
                assertTrue(unknown.album.incomplete)
                assertFalse(unknown.wearing())
                assertEquals(choice, library.leafChoice(access))
                hideOnlyEvidence(false)
                assertTrue(page().wearing())
                epochs.current { it.habitRepository.undoCompletion(app, second.second.id) }
                val lost = page()
                assertFalse(lost.wearing())
                assertNull(library.leafChoice(access))
                assertEquals(2, lost.album.entries.count { !it.qualified })
                epochs.current { it.habitRepository.logCompletion(app, second.first, 8) }
                val back = page()
                assertTrue(back.available)
                assertFalse(back.wearing())
                assertEquals(2, back.album.entries.size)
            } finally {
                assertTrue(dir.deleteRecursively())
            }
        }
}
