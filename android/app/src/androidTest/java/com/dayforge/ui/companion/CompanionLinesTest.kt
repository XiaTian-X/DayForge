package com.dayforge.ui.companion

import android.content.res.Configuration
import android.content.res.Resources
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.data.companion.CompanionActor
import com.dayforge.data.companion.CompanionActor.CAT
import com.dayforge.data.companion.CompanionActor.PANDA
import com.dayforge.data.companion.CompanionTemperament.CALM
import com.dayforge.data.companion.CompanionTemperament.GENTLE
import com.dayforge.data.companion.CompanionTemperament.HURRIED
import com.dayforge.data.companion.CompanionTemperament.PLAYFUL
import com.dayforge.data.companion.CompanionTemperament.QUIET
import com.dayforge.data.companion.CompanionTemperament.SHY
import com.dayforge.data.companion.CompanionTemperament.TACITURN
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CompanionLinesTest {
    private fun resources(locale: Locale): Resources {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val config = Configuration(app.resources.configuration).apply { setLocale(locale) }
        return app.createConfigurationContext(config).resources
    }

    private val zh = resources(Locale.SIMPLIFIED_CHINESE)
    private val en = resources(Locale.ENGLISH)
    private val languages = listOf(zh, en)
    private val speakers = listOf(CALM, HURRIED, PLAYFUL, GENTLE, SHY)
    private val operations = listOf("writing", "counting", "timer_focus", "timer_pause")
    private val poses = operations + listOf("waiting", "listening", "celebrate", "count_mark", "relief",
        "timer_saved", "concerned", "idle", "removing", "undone", "unchanged", "metric_saved", "abandoned")

    @Test fun eachSpokenAnswerMatchesItsActorOperationAndLanguage() {
        for (language in languages) {
            for (actor in CompanionActor.entries) {
                for (mood in speakers + TACITURN) {
                    val replies = operations.map { task ->
                        companionLine(language, actor, mood, "listening", operationPose = task)
                    }
                    if (mood == TACITURN) {
                        assertTrue(replies.all { it == null })
                    } else {
                        assertTrue(replies.all { !it.isNullOrBlank() })
                        assertEquals(operations.size, replies.distinct().size)
                    }
                }
            }
            for (task in operations) for (mood in speakers) {
                val cat = companionLine(language, CAT, mood, "listening", operationPose = task)
                val panda = companionLine(language, PANDA, mood, "listening", operationPose = task)
                assertNotEquals("$mood $task", cat, panda)
            }
        }
        assertEquals("我守着沙漏。", companionLine(zh, CAT, CALM, "listening", operationPose = "timer_focus"))
        assertEquals("I’ll watch the hourglass.", companionLine(en, CAT, CALM, "listening", operationPose = "timer_focus"))
        assertEquals("我靠着尾巴等你。", companionLine(zh, PANDA, CALM, "listening", operationPose = "timer_pause"))
        assertEquals("I’ll rest on my tail.", companionLine(en, PANDA, CALM, "listening", operationPose = "timer_pause"))
    }

    @Test fun quietMomentsAndDeliberateSilenceHaveNoReplacementPhrase() {
        for (language in languages) for (actor in listOf(CAT, PANDA, null)) {
            for (pose in poses) for (busy in listOf(false, true)) {
                assertNull(companionLine(language, actor, QUIET, pose, busy))
                assertNull(companionLine(language, actor, TACITURN, pose, busy))
            }
            for (mood in speakers) {
                for (pose in listOf("idle", "timer_focus", "timer_pause", "removing", "undone", "unchanged",
                        "abandoned", "metric_saved", "unknown_pose")) {
                    assertNull(companionLine(language, actor, mood, pose))
                }
                assertNull(companionLine(language, actor, mood, "relief", busy = true))
            }
            assertNull(companionLine(language, actor, SHY, "relief"))
            assertNull(companionLine(language, actor, SHY, "waiting"))
            assertNotNull(companionLine(language, actor, SHY, "listening", operationPose = "writing"))
        }
    }

    @Test fun waitingPartialSuccessAndReliefReferToDifferentEvents() {
        for (language in languages) for (actor in CompanionActor.entries) for (mood in speakers) {
            fun say(pose: String, busy: Boolean = false) = companionLine(language, actor, mood, pose, busy)
            val check = requireNotNull(say("celebrate"))
            val count = requireNotNull(say("count_mark"))
            assertNotEquals(check, count)
            assertEquals(check, say("celebrate", busy = true))
            assertEquals(count, say("count_mark", busy = true))
            val relief = say("relief")
            if (mood != SHY) assertNotNull(relief)
            val before = listOfNotNull(say("writing"), say("counting"), say("writing", true),
                say("counting", true), say("waiting"), say("concerned"))
            assertFalse(check in before)
            assertFalse(count in before)
            if (relief != null) assertFalse(relief in (before + check + count))
            if (mood != SHY) {
                assertNotEquals(say("writing"), say("writing", true))
                assertNotEquals(say("counting"), say("counting", true))
            }
        }
        assertEquals("来了！……哦，笔在这儿！", companionLine(zh, CAT, HURRIED, "writing", busy = true))
        assertEquals("呼——可算能擦汗了！", companionLine(zh, CAT, HURRIED, "relief"))
        assertEquals("算珠落位。", companionLine(zh, CAT, CALM, "count_mark"))
        assertEquals("这一行点好了。", companionLine(zh, PANDA, CALM, "count_mark"))
    }

    @Test fun allLocalizedLinesAreCompleteAndAnImportedImageNeverBorrowsProps() {
        val prop = Regex("笔|本子|算盘|珠|沙漏|尾巴|垫子|爪|耳朵|书签|纸|页|猫|" +
            "\\b(?:pen|pencil|book|bookmark|notebook|page|abacus|bead|hourglass|tail|cushion|paw|ear|whisker)s?\\b", RegexOption.IGNORE_CASE)
        val han = Regex("[一-鿿]")
        val cues = poses.map { it to null } + operations.map { "listening" to it }
        for (actor in listOf(CAT, PANDA, null)) for (mood in speakers) for ((pose, task) in cues) {
            for (busy in listOf(false, true)) {
                val chinese = companionLine(zh, actor, mood, pose, busy, task)
                val english = companionLine(en, actor, mood, pose, busy, task)
                assertEquals(chinese == null, english == null)
                if (chinese != null && english != null) {
                    assertTrue(chinese, han.containsMatchIn(chinese))
                    assertTrue(english, english.isNotBlank() && !han.containsMatchIn(english))
                    if (actor == null) {
                        assertFalse(chinese, prop.containsMatchIn(chinese))
                        assertFalse(english, prop.containsMatchIn(english))
                    }
                }
            }
        }
    }
}
