package com.dayforge.ui

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import androidx.annotation.RequiresApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import com.dayforge.sync.AutoSyncCoordinator
import dagger.hilt.android.testing.BindValue
import dagger.hilt.android.testing.HiltAndroidTest
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Ask only the target Activity to rotate. Its actual Configuration and Window must both change. */
@HiltAndroidTest
@RequiresApi(31)
@SdkSuppress(minSdkVersion = 31)
@RunWith(AndroidJUnit4::class)
class CompanionRotationWindowTest : CompanionWindowJourneyFixture() {
    @BindValue @JvmField val offlineScheduler: AutoSyncCoordinator = mockk(relaxed = true)

    @Test(timeout = 150_000) fun aFreePlacementSurvivesActualRotationAndTheOriginalCheckStillCommitsOnce() = runBlocking<Unit> {
        startWindowJourney("rotation")
        fun portrait(state: WindowState) = !state.multiWindow && state.orientation == Configuration.ORIENTATION_PORTRAIT &&
            state.metrics.height() > state.metrics.width() && state.decor.height > state.decor.width
        scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
        val initial = windowFrame("portrait_initial", ::portrait)
        val saved = placePartner(initial)
        val placed = windowFrame("portrait_placed", ::portrait) {
            (it.center - initial.character.bounds.center).getDistance() > it.width / 2
        }
        val originalCenter = placed.character.bounds.center

        scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
        fun isLandscape(state: WindowState) = !state.multiWindow && state.orientation == Configuration.ORIENTATION_LANDSCAPE &&
            state.metrics.width() > state.metrics.height() && state.decor.width > state.decor.height
        val exposed = revealOriginalCheck("landscape_column", ::isLandscape)
        val landscape = windowFrame("landscape", ::isLandscape)
        assertEquals(exposed.id, landscape.button.id)
        verifyCardExternalSlot(landscape)
        assertEquals(placed.state.taskId, landscape.state.taskId)
        assertNotEquals(placed.state.rotation, landscape.state.rotation)
        assertTrue(landscape.state.decor.width > placed.state.decor.width &&
            landscape.state.decor.height < placed.state.decor.height)
        assertEquals(saved, position())

        tapAndProve(landscape)
        scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
        val restored = windowFrame("portrait_restored", ::portrait, completed = true) {
            (originalCenter - it.center).getDistance() <= it.width / 4
        }
        assertEquals(placed.state.taskId, restored.state.taskId)
        assertEquals(placed.state.metrics, restored.state.metrics)
        assertEquals(placed.state.rotation, restored.state.rotation)
        assertEquals(saved, position())
        visibleSavedCheck("portrait_saved")
        assertEquals(saved, position())
    }
}
