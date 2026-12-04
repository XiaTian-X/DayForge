package com.dayforge.ui.components

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.R
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseOperationSource
import com.dayforge.data.local.PhysicalDatabaseEpochFixture
import com.dayforge.widget.IsolatedWidgetRefreshRule
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith

/** Exercise the dialog's actual edit and submit scopes with a real source. The separate
 * saved-delivery journeys verify persistent writes and the original rollback boundaries. */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class MetricDialogContextTest {
    @get:Rule(order = 0) val timeout = Timeout.seconds(150)
    @get:Rule(order = 1) val widgets = IsolatedWidgetRefreshRule()
    @get:Rule(order = 2) val epochs = PhysicalDatabaseEpochFixture()
    @get:Rule(order = 3) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 4) val compose = createEmptyComposeRule()

    @Before fun connect() = runBlocking<Unit> {
        hilt.inject()
        epochs.connect()
        epochs.login()
    }

    private suspend fun verifyAcrossFrame(publication: DatabaseEpochPublication) {
        val executor = Executors.newSingleThreadExecutor()
        val worker = executor.asCoroutineDispatcher()
        try {
            val retired = epochs.host.withSourceGraph(publication) { original ->
                val source = requireNotNull(DatabaseOperationSource.current())
                val job = requireNotNull(currentCoroutineContext()[Job])
                source.requireLive()
                withFrameNanos { }
                assertSame(job, currentCoroutineContext()[Job])
                assertSame(source, DatabaseOperationSource.current())
                source.requireLive()
                assertSame(original, epochs.host.boundGraph())
                assertTrue(publication.isCurrentInMemory())
                withContext(worker) {
                    assertSame(source, DatabaseOperationSource.current())
                    source.requireLive()
                    Thread.currentThread() to source
                }
            }
            // Reuse this exact worker after returning from the original source block.
            withContext(worker) {
                assertSame(retired.first, Thread.currentThread())
                assertNull(DatabaseOperationSource.current())
                val expired = runCatching { retired.second.requireLive() }.exceptionOrNull()
                assertTrue(expired is IllegalStateException)
                assertEquals("DATABASE_EPOCH_OPERATION_EXPIRED", expired?.message)
            }
        } finally {
            worker.close()
            check(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    private val metric = LinkedMetricInfo("Weight", 7, null, "kg", 1)

    @Test fun editingKeepsTheCapturedSourceUntilTheDraftCallbackReturns() = runBlocking<Unit> {
        val source = epochs.current { epochs.host.currentPublication() }
        val edited = CompletableDeferred<String>()
        ActivityScenario.launch(ComponentActivity::class.java).use { activity ->
            activity.onActivity { owner ->
                owner.setContent {
                    MaterialTheme {
                        PostCheckInDialog("Walk", listOf(metric), { _, _ -> fail("Unexpected submit") },
                            { fail("Unexpected skip") }, {}, onDraftChange = { inputs ->
                                verifyAcrossFrame(source)
                                check(edited.complete(inputs.single().inputValue))
                            }, sourcePublication = source)
                    }
                }
            }
            compose.onNodeWithText("Weight (kg)").performTextInput("12.5")
            compose.waitUntil(12_000) { edited.isCompleted }
            assertEquals("12.5", edited.await())
        }
    }

    @Test fun finalDraftAndRecordEachKeepTheirOwnSourceAcrossFrames() = runBlocking<Unit> {
        val source = epochs.current { epochs.host.currentPublication() }
        val flushed = CompletableDeferred<String>()
        val recorded = CompletableDeferred<Double>()
        ActivityScenario.launch(ComponentActivity::class.java).use { activity ->
            activity.onActivity { owner ->
                owner.setContent {
                    MaterialTheme {
                        PostCheckInDialog("Walk", listOf(metric), { values, _ ->
                            assertTrue(flushed.isCompleted)
                            verifyAcrossFrame(source)
                            check(recorded.complete(values.single().value))
                        }, { fail("Unexpected skip") }, {},
                            initialInputs = mapOf(7L to ("12.5" to "")),
                            onDraftChange = { inputs ->
                                verifyAcrossFrame(source)
                                check(flushed.complete(inputs.single().inputValue))
                            }, sourcePublication = source)
                    }
                }
            }
            val app = InstrumentationRegistry.getInstrumentation().targetContext
            compose.onNodeWithText(app.getString(R.string.post_checkin_record)).performClick()
            compose.waitUntil(12_000) { recorded.isCompleted }
            assertEquals("12.5", flushed.await())
            assertEquals(12.5, recorded.await(), 0.0)
        }
    }
}
