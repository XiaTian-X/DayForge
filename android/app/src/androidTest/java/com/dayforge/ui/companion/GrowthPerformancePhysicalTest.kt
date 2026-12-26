package com.dayforge.ui.companion

import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.data.companion.CompanionActor
import com.dayforge.data.companion.CompanionTemperament
import java.io.File
import java.util.Locale
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GrowthPerformancePhysicalTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val styles = CompanionTemperament.entries.filterNot { it == CompanionTemperament.QUIET }

    @Test fun eachClerkHasBothLanguagesAndAsidesCannotClaimABusinessResult() {
        fun localized(locale: Locale) = context.createConfigurationContext(
            Configuration(context.resources.configuration).apply { setLocale(locale) }
        )
        val zh = localized(Locale.SIMPLIFIED_CHINESE)
        val en = localized(Locale.US)
        val han = Regex("[一-鿿]")
        val claim = Regex("[0-9%]|达标|已存|成功|确认|奖励|纪念|撤销|失败|完成|落后|还差|汗|" +
            "saved|confirm|earned|award|success|complete|failed|undo|behind schedule|sweat", RegexOption.IGNORE_CASE)
        val seen = mutableSetOf<Int>()
        for (stage in GrowthStage.entries) for (actor in CompanionActor.entries) {
            for (style in CompanionTemperament.entries) {
                val id = growthLine(actor, style, stage)
                if (style == CompanionTemperament.TACITURN || style == CompanionTemperament.QUIET) {
                    assertNull(id)
                } else {
                    assertTrue("$actor $style $stage", seen.add(requireNotNull(id)))
                    val chinese = zh.getString(id)
                    val english = en.getString(id)
                    assertTrue(chinese, han.containsMatchIn(chinese))
                    assertTrue(english, english.isNotBlank() && !han.containsMatchIn(english))
                    assertFalse(chinese, claim.containsMatchIn(chinese))
                    assertFalse(english, claim.containsMatchIn(english))
                    if (actor == CompanionActor.PANDA) {
                        assertFalse(chinese, chinese.contains("笔") || chinese.contains("喵"))
                    }
                }
            }
        }
        assertEquals(80, seen.size)
    }

    private fun pixels(): IntArray {
        val image = compose.onNodeWithTag("page").captureToImage().toPixelMap()
        return IntArray(image.width * image.height) { image[it % image.width, it / image.width].toArgb() }
    }

    @Test fun sixReadablePosesPerClerkAndStageWithNoSweatOrUnrequestedLeaf() {
        val who = mutableStateOf(CompanionActor.CAT)
        val page = mutableStateOf(GrowthStage.OPEN)
        val progress = mutableFloatStateOf(1f)
        val wearing = mutableStateOf(false)
        compose.setContent {
            Row(Modifier.background(Color.White).testTag("page")) {
                for (style in styles) {
                    GrowthIllustration(who.value, style, page.value, Modifier.size(44.dp),
                        wearing.value, progress.floatValue)
                }
            }
        }
        val frames = mutableSetOf<Int>()
        val sweat = Color(0xff85daeb).toArgb()
        val leaf = Color(0xffb0dfb4).toArgb()
        for (actor in CompanionActor.entries) {
            fun at(stage: GrowthStage, fraction: Float = 1f, wear: Boolean = false): IntArray {
                compose.runOnIdle {
                    who.value = actor
                    page.value = stage
                    progress.floatValue = fraction
                    wearing.value = wear
                }
                return pixels()
            }
            val open = at(GrowthStage.OPEN)
            for (stage in GrowthStage.entries) {
                val held = at(stage)
                assertFalse("$actor $stage has a sweat drop", sweat in held)
                val side = kotlin.math.sqrt(held.size.toDouble() / styles.size).toInt()
                assertEquals(side * side * styles.size, held.size)
                for ((index, style) in styles.withIndex()) {
                    val part = IntArray(side * side) {
                        held[(it / side * styles.size + index) * side + it % side]
                    }
                    assertTrue("Repeated drawing for $actor $style $stage", frames.add(part.contentHashCode()))
                    if (stage == GrowthStage.FIRST || stage == GrowthStage.HALF || stage == GrowthStage.REACHED) {
                        // A changed outline alone cannot prove the gold tab is visible past the paw.
                        val gold = Color(0xffffc44e).toArgb()
                        assertTrue("Hidden tab for $actor $style $stage", part.indices.any { pixel ->
                            part[pixel] == gold && open[(pixel / side * styles.size + index) * side + pixel % side] != gold
                        })
                    }
                }
                val early = at(stage, .22f)
                if (stage == GrowthStage.CORRECTED) assertArrayEquals(held, early)
                else assertFalse("$actor $stage should answer once", held.contentEquals(early))
                if (stage == GrowthStage.HALF || stage == GrowthStage.OPEN || stage == GrowthStage.REACHED) {
                    assertFalse("The tab is not a souvenir", leaf in held)
                    val dressed = at(stage, wear = true)
                    assertTrue("Leaf missing on $actor $stage", leaf in dressed)
                    assertArrayEquals("Removing the leaf changed the page", held, at(stage))
                }
            }
        }
        assertEquals(96, frames.size)
    }

    @Test fun reEnablingMotionAfterAStaticReadOrInterruptionDoesNotReplayTheQuestion() {
        compose.mainClock.autoAdvance = false
        val question = mutableStateOf(0)
        val motion = mutableStateOf(false)
        compose.setContent {
            key(question.value) {
                GrowthActor(CompanionActor.PANDA, CompanionTemperament.SHY, GrowthStage.HALF,
                    84.dp, Modifier.testTag("page").background(Color.White), motion = motion.value)
            }
        }
        fun frame(): IntArray {
            compose.mainClock.advanceTimeBy(96L)
            compose.waitForIdle()
            return pixels()
        }
        val held = frame()
        compose.runOnUiThread { motion.value = true }
        assertArrayEquals(held, frame())
        compose.runOnUiThread { question.value++ }
        frame()
        compose.runOnUiThread { motion.value = false }
        assertArrayEquals(held, frame())
        compose.runOnUiThread { motion.value = true }
        assertArrayEquals(held, frame())
    }

    @Test fun theSameBeatCarriesOneStageAndAnOptionalLeafWithoutAwardLanguage() {
        val who = mutableStateOf(CompanionActor.CAT)
        val name = mutableStateOf("celebrate")
        val stage = mutableStateOf<GrowthStage?>(null)
        val equipped = mutableStateOf(false)
        val stages = listOf(GrowthStage.FIRST, GrowthStage.HALF, GrowthStage.REACHED,
            GrowthStage.TODAY_PART, GrowthStage.TODAY_ALL)
        compose.setContent {
            Row(Modifier.background(Color.White).testTag("page")) {
                for (style in styles) CompanionPerformer(who.value, style, name.value, Modifier.size(44.dp),
                    false, null, null, 0f, 1f, equipped.value, stage.value)
            }
        }
        val voices = setOf(CompanionTemperament.QUIET, CompanionTemperament.TACITURN)
        for (actor in CompanionActor.entries) {
            for ((action, pose) in listOf(CompanionActivity.CHECK to "celebrate", CompanionActivity.COUNT to "count_mark",
                    CompanionActivity.TIMER to "timer_saved")) {
                compose.runOnIdle { who.value = actor; name.value = pose; stage.value = null; equipped.value = false }
                val distinct = mutableSetOf(pixels().contentHashCode())
                for (milestone in stages) {
                    compose.runOnIdle { stage.value = milestone }
                    assertTrue("$actor $action $milestone", distinct.add(pixels().contentHashCode()))
                    for (style in CompanionTemperament.entries) {
                        for (locale in listOf(Locale.SIMPLIFIED_CHINESE, Locale.US)) {
                            val resources = context.createConfigurationContext(
                                Configuration(context.resources.configuration).apply { setLocale(locale) }).resources
                            val text = nodeLine(resources, actor, style, action, milestone)
                            if (style in voices) assertNull(text) else {
                                val line = requireNotNull(text)
                                assertFalse(line, Regex("[0-9%]|奖励|纪念|已完成|失败|获得|earned|confirmed|awarded|failed",
                                    RegexOption.IGNORE_CASE).containsMatchIn(line))
                            }
                        }
                    }
                }
                compose.runOnIdle { equipped.value = true }
                assertTrue(distinct.add(pixels().contentHashCode()))
                compose.runOnIdle { equipped.value = false; stage.value = null }
                assertTrue(pixels().contentHashCode() in distinct)
            }
        }
    }

    /** Synthetic contact sheets use the same Compose actor as the question and fitting room. */
    @Test fun captureBothClerksFromTheOpeningPageToASeparateLeafOnTheNextRound() {
        val actor = mutableStateOf(CompanionActor.CAT)
        val labels = listOf("从容", "毛躁", "俏皮", "温柔", "寡言", "害羞")
        val columns = listOf("摊开" to GrowthStage.OPEN, "首日" to GrowthStage.FIRST,
            "半程" to GrowthStage.HALF, "达标" to GrowthStage.REACHED,
            "收册" to GrowthStage.CORRECTED, "重开试戴" to GrowthStage.OPEN)
        val ink = Color(0xff352f29)
        val accent = Color(0xff226a61)
        val paper = Color(0xfffffcf6)
        compose.setContent {
            MaterialTheme {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val side = minOf((maxWidth - 58.dp) / 6, (maxHeight - 112.dp) / 6, 70.dp)
                    Column(Modifier.testTag("sheet").background(paper).padding(8.dp)) {
                        Row(Modifier.height(40.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(if (actor.value == CompanionActor.CAT) "小猫记录员" else "小熊猫记录员",
                                color = ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.width(12.dp))
                            Text("查看本轮 · 虚构试搭", color = accent, fontSize = 11.sp)
                        }
                        Row(Modifier.height(28.dp), verticalAlignment = Alignment.CenterVertically) {
                            Spacer(Modifier.width(42.dp))
                            for ((label, _) in columns) Box(Modifier.width(side), contentAlignment = Alignment.Center) {
                                Text(label, color = accent, fontSize = 10.sp)
                            }
                        }
                        for ((i, style) in styles.withIndex()) {
                            Row(Modifier.background(if (i % 2 == 0) Color(0xfff6eee0) else paper),
                                verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.width(42.dp), contentAlignment = Alignment.Center) {
                                    Text(labels[i], color = ink, fontWeight = FontWeight.Medium, fontSize = 12.sp)
                                }
                                for ((column, sample) in columns.withIndex()) {
                                    GrowthActor(actor.value, style, sample.second, side, leaf = column == columns.lastIndex)
                                }
                            }
                        }
                    }
                }
            }
        }
        val dir = outputDirectory()
        for (who in CompanionActor.entries) {
            compose.runOnIdle { actor.value = who }
            val bitmap = compose.onNodeWithTag("sheet").assertIsDisplayed().captureToImage().asAndroidBitmap()
            File(dir, "${who.code}.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        }
    }

    private fun outputDirectory(): File {
        val supplied = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")
        val root = if (supplied == null) context.filesDir else File(supplied).canonicalFile.also { target ->
            require(context.packageName == "com.dayforge.testbed")
            require(context.getExternalFilesDirs(null).filterNotNull().any { appFiles ->
                val android = appFiles.canonicalFile.parentFile?.parentFile?.parentFile ?: return@any false
                target == File(android, "media/${context.packageName}/additional_test_output")
            })
        }
        val dir = File(root, "p3-growth")
        check(dir.mkdirs() || dir.isDirectory)
        return dir
    }

    @Test fun sampleTheTwoActorsWithTheirOwnOperationAndOneAutomaticNode() {
        val chinese = context.createConfigurationContext(
            Configuration(context.resources.configuration).apply { setLocale(Locale.SIMPLIFIED_CHINESE) }).resources
        val samples = listOf(
            Triple("从容 · 打卡", CompanionActivity.CHECK, GrowthStage.FIRST),
            Triple("毛躁 · 计数", CompanionActivity.COUNT, GrowthStage.HALF),
            Triple("俏皮 · 计时", CompanionActivity.TIMER, GrowthStage.REACHED),
            Triple("温柔 · 打卡", CompanionActivity.CHECK, GrowthStage.TODAY_PART),
            Triple("寡言 · 计数", CompanionActivity.COUNT, GrowthStage.TODAY_ALL),
            Triple("害羞 · 计时", CompanionActivity.TIMER, GrowthStage.HALF)
        )
        val labels = listOf("首日", "半程", "达标", "今日部分", "今日全齐", "半程")
        val ink = Color(0xff352f29)
        val accent = Color(0xff226a61)
        val paper = Color(0xfffffcf6)
        compose.setContent {
            MaterialTheme {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val side = minOf(62.dp, (maxHeight - 244.dp) / 6)
                    Column(Modifier.fillMaxWidth().testTag("operation-sheet").background(paper).padding(8.dp)) {
                        Row(Modifier.height(40.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("成长动作", fontWeight = FontWeight.Bold, fontSize = 17.sp, color = ink)
                            Spacer(Modifier.width(14.dp))
                            Text("小猫记录员  /  小熊猫记录员", fontSize = 12.sp, color = accent)
                        }
                        for ((index, sample) in samples.withIndex()) {
                            val style = styles[index]
                            val (label, activity, node) = sample
                            val pose = when (activity) {
                                CompanionActivity.CHECK -> "celebrate"
                                CompanionActivity.COUNT -> "count_mark"
                                CompanionActivity.TIMER -> "timer_saved"
                                else -> error("Not a habit")
                            }
                            Row(Modifier.fillMaxWidth().background(if (index % 2 == 0) Color(0xfff6eee0) else paper),
                                verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.width(68.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text(label, fontSize = 11.sp, color = ink, fontWeight = FontWeight.Medium)
                                    Text(labels[index], fontSize = 10.sp, color = accent)
                                }
                                for (actor in listOf(CompanionActor.CAT, CompanionActor.PANDA)) {
                                    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                                        CompanionPerformer(actor, style, pose, Modifier.size(side), false, null, null,
                                            0f, 1f, leaf = index >= 3, stage = node)
                                        Box(Modifier.height(30.dp).padding(horizontal = 4.dp),
                                            contentAlignment = Alignment.TopCenter) {
                                            val line = nodeLine(chinese, actor, style, activity, node)
                                            if (line != null) Text(line, color = ink, fontSize = 9.sp, lineHeight = 12.sp)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        val bitmap = compose.onNodeWithTag("operation-sheet").assertIsDisplayed().captureToImage().asAndroidBitmap()
        assertTrue(bitmap.width > 0 && bitmap.height > bitmap.width)
        File(outputDirectory(), "operations.png").outputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }
}
