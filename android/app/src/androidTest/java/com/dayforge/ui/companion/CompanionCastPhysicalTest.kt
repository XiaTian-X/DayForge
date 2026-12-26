package com.dayforge.ui.companion

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.R
import com.dayforge.data.companion.*
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.data.model.CheckFactChange
import com.dayforge.domain.service.HabitCompletionOutcome
import com.dayforge.ui.CountButtonModel
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CompanionCastPhysicalTest {
    @get:Rule val compose = createComposeRule()
    private val styles = CompanionTemperament.entries.filterNot { it == CompanionTemperament.QUIET }
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val source = DatabaseEpochPublication(Any(), { true }, { it(); true }, { it() })
    private val visit = CompanionVisit { true }
    private fun uuid() = UUID.randomUUID().toString()
    private val timer = CompanionTimer(uuid(), uuid(), "Study", false, source)
    private fun entry(id: Long, kind: CompanionActivity = CompanionActivity.CHECK): CompanionAttempt {
        val row = DatabaseObjectSelection.habit(id, uuid(), source)
        return requireNotNull(visit.request(row, "Note $id", kind) { fail("No navigation") }).also {
            it.latestCompletion = { id }
            it.admitted()
        }
    }

    private fun save(check: CompanionAttempt) {
        check.check(HabitCompletionOutcome(checkChange =
            CheckFactChange(CheckFactChange.Kind.ADDED, check.selection.id)))
        check.finish()
    }

    private fun advance(ms: Long = 48) {
        compose.mainClock.advanceTimeBy(ms)
        compose.waitForIdle()
    }

    @Test fun twoOperationsNotATimerMakeABusyTurnAndEachGestureHasItsOwnEvidence() = compose.runOnUiThread {
        visit.updateTimer(timer)
        val a = entry(1)
        assertEquals("writing", a.performancePose())
        assertFalse(visit.busy)
        val b = entry(2, CompanionActivity.COUNT)
        assertTrue(visit.busy)
        assertEquals("counting", b.performancePose())
        val owner = Any()
        visit.ask(requireNotNull(visit.subject(a.selection.uuid)), owner)
        assertTrue(visit.busy)
        assertEquals("writing", visit.answerFor(owner)?.operationPose)
        val model = mockk<CountButtonModel> {
            every { commandId } returns uuid()
            every { kind } returns CountButtonModel.Kind.SAVED_ADD
        }
        b.count(model)
        b.finish()
        assertEquals("count_mark", b.performancePose())
        assertSame(a, visit.answerFor(owner)?.attempt)
        assertTrue(visit.busy)
        a.localCheck(CheckFactChange(CheckFactChange.Kind.ADDED, 1))
        assertEquals("waiting", a.performancePose())
        assertFalse(a.hasSavedReceipt)
        save(a)
        assertEquals("celebrate", a.performancePose())
        assertNull(visit.relief)
        assertFalse(visit.busy)
        assertEquals("timer_focus", visit.timerPose)
        val c = entry(3)
        c.removing()
        assertEquals("removing", c.performancePose())
        c.check(HabitCompletionOutcome(checkChange = CheckFactChange(CheckFactChange.Kind.REMOVED, 3)))
        c.finish()
        assertEquals("undone", c.performancePose())
        val d = entry(4)
        d.failed(IllegalStateException("no receipt"))
        d.finish()
        assertEquals("concerned", d.performancePose())
        assertFalse(visit.busy)
        assertNull(visit.relief)
        val metric = entry(5, CompanionActivity.METRIC)
        metric.metricSaved(MetricPresentation(metric.selection).also { assertTrue(it.confirm(uuid())) })
        assertEquals("metric_saved", metric.performancePose())
        val stop = entry(6, CompanionActivity.TIMER)
        stop.result(CompanionPhase.SAVED)
        assertEquals("idle", stop.performancePose())
        assertEquals("idle", importedPose("waiting"))
        assertEquals("writing", importedPose("counting"))
        assertEquals("timer_pause", importedPose("listening", "timer_pause"))
        assertEquals("idle", importedPose("relief"))
    }

    @Test fun aVerifiedThreeEntryGroupRelaxesOnceAndInterruptionOrRevocationCancelsTheTail() {
        compose.mainClock.autoAdvance = false
        var pose = ""
        var times = 0
        compose.setContent {
            val value = companionStageFrame(visit, visit.current, visit.activeAnswer(), visit.waitingAttempt(),
                interrupted = false, builtin = true, temperament = CompanionTemperament.HURRIED).pose
            SideEffect {
                if (value == "relief" && pose != value) times++
                pose = value
            }
        }
        lateinit var c: CompanionAttempt
        compose.runOnUiThread {
            visit.updateTimer(timer)
            val a = entry(1)
            val b = entry(2)
            save(b)
            c = entry(3)
            save(a)
            visit.updateTimer(timer.copy(paused = true))
        }
        advance(1_000)
        assertEquals("writing", pose)
        assertEquals(0, times)
        compose.runOnUiThread { save(c) }
        advance(880)
        assertEquals("relief", pose)
        advance(800)
        assertEquals("timer_pause", pose)
        assertEquals(1, times)
        fun pair(id: Long) {
            val a = entry(id)
            val b = entry(id + 1)
            save(a)
            save(b)
        }
        compose.runOnUiThread { pair(10) }
        advance(400)
        compose.runOnUiThread { entry(12) }
        advance(1_000)
        assertEquals("writing", pose)
        compose.runOnUiThread {
            requireNotNull(visit.waitingAttempt()).finish()
            val a = entry(20)
            val b = entry(21)
            save(a)
            a.latestCompletion = { null }
            save(b)
        }
        advance(1_600)
        assertEquals(1, times)
        assertEquals("timer_pause", pose)
        assertNull(visit.relief)
    }

    @Test fun reducedMotionShowsOnlyOneEndingAndSwitchingItOnRetiresTheOldGestureImmediately() {
        compose.mainClock.autoAdvance = false
        val scale = mutableFloatStateOf(0f)
        var pose = ""
        compose.setContent {
            val current = companionStageFrame(visit, visit.current, null, visit.waitingAttempt(),
                false, true, CompanionTemperament.HURRIED, scale.floatValue).pose
            SideEffect { pose = current }
        }
        compose.runOnUiThread {
            visit.updateTimer(timer)
            val first = entry(1)
            val second = entry(2)
            save(first)
            save(second)
        }
        advance(80)
        assertEquals("relief", pose)
        advance(490)
        assertEquals("timer_focus", pose)
        advance(250)
        assertEquals("timer_focus", pose)
        compose.runOnUiThread { scale.floatValue = 1f }
        advance()
        compose.runOnUiThread { save(entry(3)) }
        advance(130)
        assertEquals("celebrate", pose)
        compose.runOnUiThread {
            visit.updateTimer(timer.copy(paused = true))
            scale.floatValue = 0f
        }
        advance()
        assertEquals("timer_pause", pose)
        compose.runOnUiThread { scale.floatValue = 1f }
        advance(150)
        assertEquals("timer_pause", pose)
    }

    @Test fun closingTheQuestionInTheSameFrameAsAnotherReceiptCannotReplayIt() {
        val first = entry(1)
        val second = entry(2)
        val owner = Any()
        compose.mainClock.autoAdvance = false
        var pose = ""
        compose.setContent {
            val current = companionStageFrame(visit, visit.current, visit.activeAnswer(),
                visit.waitingAttempt(), false, true, CompanionTemperament.CALM).pose
            SideEffect { pose = current }
        }
        compose.runOnUiThread { visit.ask(requireNotNull(visit.subject(first.selection.uuid)), owner) }
        advance()
        assertEquals("listening", pose)
        compose.runOnUiThread {
            save(second)
            visit.closeAnswer(owner)
        }
        advance()
        assertTrue(second.hasSavedReceipt)
        assertTrue(second.answeredDuringResult)
        assertEquals("writing", pose)
        assertSame(first, visit.subject(first.selection.uuid)?.attempt)
        advance(850)
        assertEquals("writing", pose)
    }

    @Test fun inquiryKeepsOneNamedFactAndTaciturnNeverFallsBackToTheLegacyLine() {
        val input = entry(1)
        val initial = CompanionCast().withActor(CompanionActor.CAT).withTemperament(CompanionTemperament.CALM)
        val cast = mutableStateOf(initial)
        compose.setContent {
            val active = CompanionDisplay(false, { true }, mode = CompanionMode.FULL, cast = cast.value)
            CompositionLocalProvider(LocalCompanionInquiry provides visit, LocalInquiryCast provides active) {
                MaterialTheme { CompanionCardInquiry(input.selection.uuid) }
            }
        }
        compose.onNodeWithTag("companion-ask-${input.selection.uuid}").performClick()
        val named = "${input.name} · " + context.getString(R.string.companion_recording)
        val line = requireNotNull(companionLine(context.resources, initial.actor, CompanionTemperament.CALM,
            "listening", operationPose = "writing"))
        fun singleFact() {
            compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion), true)
                .assertCountEquals(1)
            compose.onNodeWithTag("companion-answer-${input.selection.uuid}", true).assertContentDescriptionEquals(named)
        }
        singleFact()
        compose.onNodeWithText(line, useUnmergedTree = true).assertIsDisplayed()
        compose.runOnIdle { cast.value = initial.withTemperament(CompanionTemperament.TACITURN) }
        singleFact()
        compose.onNodeWithText(line, useUnmergedTree = true).assertDoesNotExist()
        compose.runOnIdle { save(input) }
        compose.onNodeWithText(context.getString(R.string.companion_check_saved), useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("companion-answer-${input.selection.uuid}", true)
            .assertContentDescriptionEquals("${input.name} · " + context.getString(R.string.companion_confirmed))
    }

    /** Native frames only, without any account, history or screen content. */
    @Test fun captureBothProductionCastsWithTheSameSixReadingMoments() {
        val who = mutableStateOf(CompanionActor.CAT)
        val columns = listOf("counting" to "双笔", "listening" to "应问", "count_mark" to "计数",
            "relief" to "收尾", "timer_focus" to "陪读", "timer_pause" to "暂停")
        val names = mapOf(CompanionTemperament.CALM to "从容", CompanionTemperament.HURRIED to "毛躁",
            CompanionTemperament.PLAYFUL to "俏皮", CompanionTemperament.GENTLE to "温柔",
            CompanionTemperament.TACITURN to "寡言", CompanionTemperament.SHY to "害羞")
        val ink = Color(0xff352f29)
        val accent = Color(0xff226a61)
        val paper = Color(0xfffffcf6)
        compose.setContent {
            MaterialTheme {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val side = minOf((maxWidth - 58.dp) / 6, (maxHeight - 112.dp) / 6, 64.dp)
                    Column(Modifier.testTag("cast-proof").background(paper).padding(8.dp)) {
                        Row(Modifier.height(40.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(if (who.value == CompanionActor.CAT) "小猫记录员" else "小熊猫记录员",
                                fontSize = 18.sp, fontWeight = FontWeight.Bold, color = ink)
                            Spacer(Modifier.width(12.dp))
                            Text("阅读计时中 · 插记两笔", color = accent, fontSize = 11.sp)
                        }
                        Row(Modifier.height(26.dp), verticalAlignment = Alignment.CenterVertically) {
                            Spacer(Modifier.width(42.dp))
                            for ((_, label) in columns) Box(Modifier.width(side), contentAlignment = Alignment.Center) {
                                Text(label, color = accent, fontSize = 11.sp)
                            }
                        }
                        for ((index, style) in styles.withIndex()) {
                            Row(Modifier.background(if (index % 2 == 0) Color(0xfff6eee0) else paper),
                                verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.width(42.dp), contentAlignment = Alignment.Center) {
                                    Text(names.getValue(style), color = ink, fontWeight = FontWeight.Medium, fontSize = 12.sp)
                                }
                                for ((pose, _) in columns) {
                                    CompanionActorArt(who.value, style, pose, side,
                                        busy = pose in setOf("counting", "listening", "count_mark"),
                                        timerPose = if (pose == "timer_pause") pose else "timer_focus",
                                        operationPose = if (pose == "listening") "writing" else "counting")
                                }
                            }
                        }
                    }
                }
            }
        }
        val supplied = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")
        val root = if (supplied == null) context.filesDir else File(supplied).canonicalFile.also { target ->
            require(context.packageName == "com.dayforge.testbed")
            require(context.getExternalFilesDirs(null).filterNotNull().any { appFiles ->
                val android = appFiles.canonicalFile.parentFile?.parentFile?.parentFile ?: return@any false
                target == File(android, "media/${context.packageName}/additional_test_output")
            })
        }
        val dir = File(root, "p2-cast")
        check(dir.mkdirs() || dir.isDirectory)
        for (actor in CompanionActor.entries) {
            compose.runOnIdle { who.value = actor }
            val bitmap = compose.onNodeWithTag("cast-proof").assertIsDisplayed().captureToImage().asAndroidBitmap()
            File(dir, "${actor.code}.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        }
    }

    private fun pixels(tag: String): IntArray {
        val image = compose.onNodeWithTag(tag, true).captureToImage().toPixelMap()
        return IntArray(image.width * image.height) { image[it % image.width, it / image.width].toArgb() }
    }

    @Test fun bothClerksHaveDistinctStaticExpressionsToolsAndCancellableGestures() {
        val actor = mutableStateOf(CompanionActor.CAT)
        val pose = mutableStateOf("writing")
        val busy = mutableStateOf(false)
        val progress = mutableFloatStateOf(1f)
        val motion = mutableFloatStateOf(0f)
        compose.setContent {
            Row(Modifier.background(Color.White).testTag("lineup")) {
                for (style in styles) CompanionPerformer(actor.value, style, pose.value,
                    Modifier.size(48.dp).testTag(style.name), busy.value, null, "writing",
                    motion.floatValue, progress.floatValue)
            }
        }
        val shapes = mutableSetOf<Int>()
        val resting = mutableSetOf<Int>()
        for (who in CompanionActor.entries) {
            fun at(frame: String, overlap: Boolean = false, fraction: Float = 1f, quiet: Float = 0f): IntArray {
                compose.runOnIdle {
                    actor.value = who
                    pose.value = frame
                    busy.value = overlap
                    progress.floatValue = fraction
                    motion.floatValue = quiet
                }
                return pixels("lineup")
            }
            val single = at("writing")
            val crowded = at("writing", true)
            assertFalse(single.contentEquals(crowded))
            for (style in styles) assertTrue("Repeated waiting frame: $who $style",
                shapes.add(pixels(style.name).contentHashCode()))
            assertFalse(crowded.contentEquals(at("counting", true)))
            assertFalse(at("celebrate").contentEquals(at("count_mark")))
            assertFalse(at("timer_focus").contentEquals(at("timer_pause")))
            for (style in styles) assertTrue("Repeated pause: $who $style",
                resting.add(pixels(style.name).contentHashCode()))
            for (name in listOf("timer_focus", "timer_pause", "writing", "counting")) {
                assertFalse("$who $name must move", at(name).contentEquals(at(name, quiet = 1f)))
            }
            for (name in listOf("listening", "relief", "celebrate", "count_mark")) {
                assertFalse("$who $name must have a distinct gesture",
                    at(name, fraction = 0.38f).contentEquals(at(name)))
            }
            assertArrayEquals(single, at("writing"))
        }
        assertEquals(12, shapes.size)
        assertEquals(12, resting.size)
    }
}
