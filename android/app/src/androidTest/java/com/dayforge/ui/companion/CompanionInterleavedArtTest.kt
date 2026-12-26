package com.dayforge.ui.companion

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.data.companion.CompanionActor
import com.dayforge.data.companion.CompanionTemperament
import java.util.Locale
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Render the actual held poses. A label or a change somewhere on the canvas
 * cannot demonstrate that the bead, dot or pencil stroke stayed off the page. */
@RunWith(AndroidJUnit4::class)
class CompanionInterleavedArtTest {
    @get:Rule val compose = createComposeRule()
    private val styles = CompanionTemperament.entries.filter { it != CompanionTemperament.QUIET }
    private val ink = Color(0xff4a3029)
    private val gold = Color(0xffffc44e)
    private val pine = Color(0xff215c55)
    private val teal = Color(0xff36887a)
    private val sweat = Color(0xff85daeb)

    private data class Moment(
        val actor: CompanionActor,
        val pose: String,
        val operation: String?,
        val timer: String?,
        val busy: Boolean
    )

    private val current = mutableStateOf(Moment(CompanionActor.CAT, "idle", null, null, false))

    private fun mount() {
        compose.setContent {
            val frame = current.value
            Row(Modifier.background(Color.White).testTag("tools")) {
                for (style in styles) CompanionPerformer(frame.actor, style, frame.pose, Modifier.size(48.dp),
                    frame.busy, frame.timer, frame.operation, motion = 0f, progress = 1f)
            }
        }
    }

    private class Still(val cells: List<IntArray>, private val side: Int) {
        // The same centered 104-unit stage and 3-unit outer margin as CompanionPerformer.
        fun has(index: Int, color: Color, xs: IntRange, ys: IntRange): Boolean {
            fun at(position: Int) = ((position + 3.5f) * side / 110f).toInt()
            val expected = color.toArgb()
            // Permit only rounding in the device's opaque sRGB readback.
            fun near(value: Int, shift: Int) = abs((value shr shift and 255) - (expected shr shift and 255)) <= 2
            for (y in ys) for (x in xs) {
                val pixel = cells[index][at(y) * side + at(x)]
                if ((pixel ushr 24) == 255 && near(pixel, 16) && near(pixel, 8) && near(pixel, 0)) return true
            }
            return false
        }
    }

    private fun draw(actor: CompanionActor, pose: String, operation: String? = null, timer: String? = null,
        busy: Boolean = true): Still {
        compose.runOnIdle { current.value = Moment(actor, pose, operation, timer, busy) }
        val image = compose.onNodeWithTag("tools").assertIsDisplayed().captureToImage().toPixelMap()
        val side = image.height
        assertEquals(styles.size * side, image.width)
        return Still(styles.indices.map { i ->
            IntArray(side * side) { image[i * side + it % side, it / side].toArgb() }
        }, side)
    }

    @Test fun earlyReadsAndQuestionsKeepTheUnmarkedCounterForBothClerks() {
        mount()
        for (actor in CompanionActor.entries) {
            val ready = draw(actor, "counting", "counting")
            val reading = draw(actor, "waiting", "counting")
            val reply = draw(actor, "listening", "counting")
            val saved = draw(actor, "count_mark", "counting")
            for ((i, style) in styles.withIndex()) {
                val who = "$actor $style"
                assertFalse(who, ready.cells[i].contentEquals(reading.cells[i]))
                for (early in listOf(ready, reading, reply)) {
                    if (actor == CompanionActor.CAT) {
                        assertTrue("$who keeps the gold bead on the left", early.has(i, gold, 34..44, 60..80))
                        assertFalse("$who moved a bead before confirmation", early.has(i, gold, 56..68, 60..80))
                    } else {
                        // The top rings stay visible, but the lower writing area must be blank.
                        val rise = if (style == CompanionTemperament.SHY && early !== reply) 9 else 0
                        assertTrue("$who lost its notebook", early.has(i, ink, 37..65, (60 - rise)..(65 - rise)))
                        assertFalse("$who marked the page early", early.has(i, pine, 49..61, (76 - rise)..(88 - rise)))
                    }
                }
                if (actor == CompanionActor.CAT) {
                    assertFalse(who, saved.has(i, gold, 34..44, 60..80))
                    assertTrue(who, saved.has(i, gold, 56..68, 60..80))
                } else {
                    assertTrue(who, saved.has(i, pine, 49..61, 70..88))
                }
            }
        }
    }

    @Test fun aCheckWaitsWithALiftedPenAndOnlyAConfirmedAdditionWritesOnThePage() {
        mount()
        for (actor in CompanionActor.entries) {
            val ready = draw(actor, "writing", "writing")
            val reading = draw(actor, "waiting", "writing")
            val removing = draw(actor, "waiting", "removing")
            val undone = draw(actor, "undone", "removing")
            val unchanged = draw(actor, "unchanged")
            val concern = draw(actor, "concerned")
            val saved = draw(actor, "celebrate", "writing")
            val relief = draw(actor, "relief", busy = false)
            for ((i, style) in styles.withIndex()) {
                val who = "$actor $style"
                assertTrue(who, reading.has(i, gold, 12..41, 25..66))
                assertFalse(who, reading.cells[i].contentEquals(ready.cells[i]))
                assertFalse(who, reading.cells[i].contentEquals(removing.cells[i]))
                for (before in listOf(ready, reading, removing, undone, unchanged, concern)) {
                    assertFalse("$who must not add a check", before.has(i, pine, 33..42, 75..82))
                }
                assertTrue("$who must show the stroke", saved.has(i, pine, 33..42, 75..82))
                val rushed = style == CompanionTemperament.HURRIED
                assertEquals(who, rushed, ready.has(i, sweat, 60..100, 15..55))
                assertEquals(who, rushed, saved.has(i, sweat, 60..100, 15..55))
                for (neutral in listOf(removing, concern, relief)) {
                    assertFalse(who, neutral.has(i, sweat, 60..100, 15..55))
                }
            }
        }
    }

    @Test fun eachReadingContextSurvivesAnInsertionAndRestoresItsOwnQuietPose() {
        mount()
        for (actor in CompanionActor.entries) {
            val focus = draw(actor, "timer_focus", timer = "timer_focus", busy = false)
            val rest = draw(actor, "timer_pause", timer = "timer_pause", busy = false)
            val active = draw(actor, "waiting", "counting", "timer_focus")
            val paused = draw(actor, "waiting", "counting", "timer_pause")
            val backToRest = draw(actor, "timer_pause", "counting", "timer_pause")
            val backToFocus = draw(actor, "timer_focus", "writing", "timer_focus")
            for ((i, style) in styles.withIndex()) {
                val who = "$actor $style"
                assertFalse(who, active.cells[i].contentEquals(paused.cells[i]))
                // A running timer keeps the cat's hourglass or the panda's upright side book.
                val tool = if (actor == CompanionActor.CAT) gold else teal
                assertTrue(who, active.has(i, tool, 88..99, 68..87))
                assertFalse(who, paused.has(i, tool, 88..99, 68..81))
                assertTrue(who, paused.has(i, teal, 88..97, 87..96))
                assertFalse(who, focus.cells[i].contentEquals(rest.cells[i]))
                assertArrayEquals(who, focus.cells[i], backToFocus.cells[i])
                assertArrayEquals(who, rest.cells[i], backToRest.cells[i])
            }
        }
    }

    @Test fun neitherLanguageBorrowsACountLineForAWithdrawalOrForAnIntentionallySilentReader() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        for (locale in listOf(Locale.SIMPLIFIED_CHINESE, Locale.ENGLISH)) {
            val resources = app.createConfigurationContext(Configuration(app.resources.configuration).apply {
                setLocale(locale)
            }).resources
            for (actor in listOf(CompanionActor.CAT, CompanionActor.PANDA, null)) {
                for (style in styles + CompanionTemperament.QUIET) {
                    for (pose in listOf("waiting", "listening")) {
                        assertNull(companionLine(resources, actor, style, pose, busy = true, operationPose = "removing"))
                    }
                    val waiting = companionLine(resources, actor, style, "waiting", true, "counting")
                    if (style in listOf(CompanionTemperament.TACITURN, CompanionTemperament.SHY, CompanionTemperament.QUIET)) {
                        assertNull(waiting)
                    } else {
                        assertNotNull(waiting)
                        assertNotEquals(waiting, companionLine(resources, actor, style, "count_mark"))
                        assertNotEquals(waiting, companionLine(resources, actor, style, "relief"))
                    }
                }
            }
        }
    }
}
