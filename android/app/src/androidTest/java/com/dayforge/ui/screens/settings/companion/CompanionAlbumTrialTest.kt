package com.dayforge.ui.screens.settings.companion

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.R
import com.dayforge.data.companion.CompanionActor
import com.dayforge.data.companion.CompanionCast
import com.dayforge.data.companion.CompanionMode
import com.dayforge.data.companion.CompanionTemperament
import com.dayforge.ui.companion.GrowthStage
import com.dayforge.ui.companion.growthLine
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CompanionAlbumTrialTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val cast = mutableStateOf(CompanionCast().withActor(CompanionActor.CAT)
        .withTemperament(CompanionTemperament.CALM))
    private val image = mutableStateOf<TrialMaterial>(TrialMaterial.Builtin)
    private val mode = mutableStateOf(CompanionMode.FULL)

    @Test fun reachingContinuingAndRestartingAfterFailureNeverGrantAConfirmation() {
        val reached = AlbumTrial()
        assertEquals(4, reached.active.days)
        assertTrue(reached.active.reached)
        assertSame(reached, reached.restart())
        assertSame(reached, reached.fail())
        val extra = reached.advance()
        assertEquals(5, extra.active.days)
        assertFalse(extra.tryOn().wearing)
        assertTrue(extra.entries.isEmpty())
        val failed = extra.undo().undo().fail()
        assertEquals(AlbumStatus.FAILED, failed.active.status)
        assertSame(failed, failed.confirm())
        val next = failed.restart()
        assertEquals(AlbumRound.READING_AGAIN, next.active.round)
        assertEquals(0, next.active.days)
        assertTrue(next.entries.isEmpty())
        assertFalse(next.available)
        val ready = next.advance().advance().advance()
        assertSame(ready, ready.confirm(AlbumRound.READING))
        assertEquals(AlbumRound.READING_AGAIN, ready.confirm().entries.single().round)
    }

    @Test fun replayMissingReadCorrectionAndRequalificationKeepTheOriginalResult() {
        val first = AlbumRound.READING
        val closed = AlbumTrial().advance().confirm()
        assertSame(closed, closed.confirm())
        assertTrue(closed.available)
        assertFalse(closed.wearing)
        val retained = closed.tryOn().undo()
        assertTrue(retained.wearing)
        assertEquals(4, retained.entries.single().days)
        val missing = retained.setReadable(first, false)
        assertEquals(AlbumStatus.MISSING, missing.active.status)
        assertFalse(missing.wearing)
        assertFalse(missing.available)
        assertSame(missing, missing.undo())
        assertSame(missing, missing.restore(first))
        val visible = missing.setReadable(first, true)
        assertTrue(visible.wearing)
        val corrected = visible.undo()
        assertEquals(AlbumStatus.CORRECTED, corrected.active.status)
        assertFalse(corrected.available)
        assertFalse(corrected.wearing)
        assertSame(corrected, corrected.confirm())
        val restored = corrected.restore(first)
        assertTrue(restored.available)
        assertFalse(restored.wearing)
        assertEquals(5, restored.entries.single().confirmedAt)
        assertEquals(4, restored.entries.single().days)
        assertTrue(restored.tryOn().wearing)
    }

    @Test fun otherRoundsProtectTheSameLeafAndKeepTargetsAndDaysIndependent() {
        val reading = AlbumTrial().confirm().tryOn().restart()
        val second = reading.advance().advance().advance().confirm()
        val water = second.switchHabit()
        assertEquals(0, water.active.days)
        assertTrue(water.wearing)
        val both = water.advance().advance().confirm().restart()
        val targets = mapOf(AlbumRound.READING to 4, AlbumRound.READING_AGAIN to 3, AlbumRound.WATER to 2)
        assertEquals(targets, both.entries.associate { it.round to it.round.target })
        assertEquals(0, both.active.days)
        val checked = both.undo(AlbumRound.READING).undo(AlbumRound.READING_AGAIN)
        assertTrue(checked.wearing)
        val hidden = checked.setReadable(AlbumRound.WATER, false)
        assertFalse(hidden.wearing)
        val back = hidden.setReadable(AlbumRound.WATER, true)
        assertTrue(back.wearing)
        assertEquals(AlbumRound.READING_AGAIN, back.switchHabit().active.round)
        assertEquals(AlbumRound.WATER_AGAIN, back.switchHabit().switchHabit().active.round)
        assertEquals(0, back.active.days)
        assertEquals(3, back.remove().entries.size)
        assertFalse(back.remove().wearing)
        assertFalse(AlbumTrial().available)
    }

    private fun show() {
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    CompanionTrial(image.value, TrialMaterial.Builtin, cast.value, mode.value)
                }
            }
        }
        touch("trial-scene-ALBUM")
    }

    private fun node(tag: String) = compose.onNodeWithTag(tag)

    private fun touch(tag: String) {
        node(tag).performScrollTo().assertIsDisplayed().assertIsEnabled().performTouchInput { click(center) }
    }

    private fun checkProgress(round: AlbumRound, days: Int) {
        val title = compose.activity.getString(R.string.album_round, compose.activity.getString(round.title), round.number)
        node("album-current").assertTextContains(compose.activity.getString(R.string.album_progress, title, days, round.target), true)
    }

    @Test fun previewShowsTheSameChoiceAcrossActorsAndLeavesNoStateOutsideTheScene() {
        show()
        checkProgress(AlbumRound.READING, 4)
        val line = requireNotNull(growthLine(CompanionActor.CAT, CompanionTemperament.CALM, GrowthStage.REACHED))
        node("album-line").assertTextEquals(compose.activity.getString(line))
        node("album-empty").assertExists()
        touch("album-next")
        checkProgress(AlbumRound.READING, 5)
        node("album-leaf").assertDoesNotExist()
        touch("album-confirm")
        node("album-wearing").assertDoesNotExist()
        touch("album-equip")
        node("album-wearing").assertExists()
        touch("album-restart")
        checkProgress(AlbumRound.READING_AGAIN, 0)
        touch("album-switch")
        checkProgress(AlbumRound.WATER, 0)
        compose.runOnIdle {
            cast.value = cast.value.withActor(CompanionActor.PANDA).withTemperament(CompanionTemperament.TACITURN)
        }
        node("album-actor-PANDA").performScrollTo().assertIsDisplayed()
        node("album-wearing").assertExists()
        node("album-line").assertDoesNotExist()
        compose.runOnIdle { image.value = TrialMaterial.Unavailable }
        node("album-actor-PANDA").assertDoesNotExist()
        node("album-wearing").assertDoesNotExist()
        node("trial-image-status").assertExists()
        compose.runOnIdle { image.value = TrialMaterial.Builtin }
        node("album-wearing").assertExists()
        touch("album-equip")
        node("album-wearing").assertDoesNotExist()
        node("album-entry-READING").assertExists()
        touch("trial-scene-FOCUS")
        node("album-leaf").assertDoesNotExist()
        touch("trial-scene-ALBUM")
        node("album-empty").assertExists()
        checkProgress(AlbumRound.READING, 4)
    }

    @Test fun simulatedReadLossHidesOldFiguresAndCorrectionKeepsOneOtherQualifiedRound() {
        show()
        touch("album-confirm")
        touch("album-equip")
        touch("album-switch")
        touch("album-next")
        touch("album-next")
        touch("album-confirm")
        compose.onAllNodesWithTag("album-leaf").assertCountEquals(1)
        touch("album-undo-READING")
        node("album-entry-READING").assertTextContains(compose.activity.getString(R.string.album_corrected), true)
        node("album-wearing").assertExists()
        touch("album-read-WATER")
        node("album-leaf").assertDoesNotExist()
        node("album-wearing").assertDoesNotExist()
        val title = compose.activity.getString(R.string.album_round, compose.activity.getString(R.string.trial_water), 1)
        val missing = compose.activity.getString(R.string.trial_status, title, compose.activity.getString(R.string.album_missing))
        node("album-entry-WATER").assertTextEquals(missing)
        node("album-current").assertTextEquals(missing)
        touch("album-read-WATER")
        node("album-wearing").assertExists()
        touch("album-undo-WATER")
        node("album-leaf").assertDoesNotExist()
        touch("album-restore-READING")
        node("album-wearing").assertDoesNotExist()
        compose.onAllNodesWithTag("album-entry-READING").assertCountEquals(1)
        touch("album-equip")
        node("album-wearing").assertExists()
        compose.runOnIdle { mode.value = CompanionMode.COMPACT }
        node("album-current").assertExists()
        node("album-actor-CAT").assertDoesNotExist()
        node("album-equip").assertDoesNotExist()
        compose.runOnIdle { mode.value = CompanionMode.OFF }
        node("album-current").assertDoesNotExist()
        node("album-entry-READING").assertDoesNotExist()
        compose.runOnIdle { mode.value = CompanionMode.FULL }
        node("album-empty").assertExists()
        node("album-wearing").assertDoesNotExist()
    }
}
