package com.dayforge.ui.components

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.local.DatabaseOperationSource
import com.dayforge.data.local.PhysicalDatabaseEpochFixture
import com.dayforge.data.repository.HistoricalTimerStop
import com.dayforge.ui.metrics.PageTimerStop
import com.dayforge.widget.IsolatedWidgetRefreshRule
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith

/** The synthetic label only selects the real menu action. The Host, publication, frame
 * dispatch and disposal are real. CompanionNavigationJourneyTest exercises the saved Stop. */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class TimerInvitationContextTest {
    @get:Rule(order = -3) val timeout = Timeout.seconds(150)
    @get:Rule(order = -2) val widgets = IsolatedWidgetRefreshRule()
    @get:Rule(order = 0) val epochs = PhysicalDatabaseEpochFixture()
    @get:Rule(order = 1) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 2) val compose = createEmptyComposeRule()

    @Before fun connect() = runBlocking<Unit> {
        hilt.inject()
        epochs.connect()
        epochs.login()
    }

    private val visible = mutableStateOf(true)

    private suspend fun withMenu(
        action: suspend (PageTimerStop) -> Unit,
        verify: suspend (PageTimerStop) -> Unit
    ) {
        val publication = epochs.current { epochs.host.currentPublication() }
        val entry = PageTimerStop.Earlier(HistoricalTimerStop("session", 1, "habit", "Reading", 1L), publication)
        ActivityScenario.launch(ComponentActivity::class.java).use { activity ->
            activity.onActivity { owner ->
                owner.setContent {
                    MaterialTheme {
                        if (visible.value) MetricInvitationMenu(emptyList(), { error("Unexpected invitation") },
                            listOf(entry), { selected, decision ->
                                check(selected === entry && decision == null)
                                action(selected)
                                null
                            }, { error("Unexpected navigation") })
                    }
                }
            }
            verify(entry)
        }
    }

    private fun tap() {
        compose.onNode(hasClickAction() and hasText("Reading", substring = true)).performClick()
    }

    @Test fun frameResumptionStillUsesTheOriginalDatabaseOperation() = runBlocking<Unit> {
        val completed = CompletableDeferred<Unit>()
        withMenu({ entry ->
            epochs.host.withSourceGraph(entry.publication) { original ->
                assertSame(original, epochs.host.boundGraph())
                val source = requireNotNull(DatabaseOperationSource.current())
                source.requireLive()
                withFrameNanos { }
                assertSame(source, DatabaseOperationSource.current())
                source.requireLive()
                assertSame(original, epochs.host.boundGraph())
                assertTrue(epochs.host.currentPublication().isCurrentInMemory())
            }
            check(completed.complete(Unit))
        }) {
            tap()
            compose.waitUntil(12_000) { completed.isCompleted }
        }
    }

    @Test fun removingTheMenuCancelsItsSuspendedRead() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>()
        val exited = CompletableDeferred<Unit>()
        withMenu({ entry ->
            try {
                epochs.host.withSourceGraph(entry.publication) {
                    entered.complete(Unit)
                    awaitCancellation()
                }
            } finally {
                exited.complete(Unit)
            }
        }) {
            tap()
            compose.waitUntil(12_000) { entered.isCompleted }
            compose.runOnIdle { visible.value = false }
            compose.waitUntil(12_000) { exited.isCompleted }
        }
    }

    @Test fun anOldMenuCannotRebindAfterTheOriginalGraphIsRetired() = runBlocking<Unit> {
        val refusal = CompletableDeferred<String>()
        withMenu({ entry ->
            try {
                epochs.host.withSourceGraph(entry.publication) { error("Retired entry reached a new graph") }
            } catch (failure: IllegalStateException) {
                refusal.complete(requireNotNull(failure.message))
            }
        }) { entry ->
            epochs.clearAndAwaitReplacement()
            assertFalse(entry.publication.isCurrentInMemory())
            tap()
            compose.waitUntil(12_000) { refusal.isCompleted }
            assertEquals("DATABASE_EPOCH_INPUT_EXPIRED", refusal.await())
        }
    }
}
