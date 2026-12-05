package com.dayforge

import androidx.test.ext.junit.runners.AndroidJUnit4
import android.content.Context
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FormattedStringResourceTest {

    @Test
    fun aReadFailureDoesNotClaimThatAnEarlierWriteWasRolledBack() {
        val english = localizedContext("en")
        val chinese = localizedContext("zh-CN")
        assertEquals("Could not load your data. Reload and check your records before trying the action again.",
            english.getString(R.string.data_read_failed))
        assertEquals("暂时无法读取数据。请重新读取，核对记录后再操作。",
            chinese.getString(R.string.data_read_failed))
        assertEquals("You can also go back and reopen the details to check your records.",
            english.getString(R.string.detail_read_reopen))
        assertEquals("也可以返回上一页，重新打开详情核对记录。",
            chinese.getString(R.string.detail_read_reopen))
    }

    @Test
    fun englishFormatArgumentsPreserveTheirMeaning() {
        val context = localizedContext("en")

        assertEquals(
            "Next: Habit (in 5 min)",
            context.getString(R.string.widget_focus_next_in, "Habit", "5 min")
        )
        assertEquals(
            "Today: 1 / 4",
            context.getString(R.string.notification_count_progress, 1L, 4)
        )
        // User-approved compact copy omits a paused suffix; numeric meaning remains unchanged.
        assertEquals(
            "03:07 left / 5 min",
            context.getString(R.string.timer_remaining_paused_format, 3, 7, 5)
        )
        assertEquals(
            "Elapsed 03:07 / 5 min",
            context.getString(R.string.timer_elapsed_paused_format, 3, 7, 5)
        )
    }

    @Test
    fun progressAndMetricConfigurationPreserveValuesInBothLanguages() {
        val english = localizedContext("en")
        val chinese = localizedContext("zh-CN")
        assertEquals("Completed 7 / Target 30", english.getString(R.string.habit_target_progress_format, 7, 30))
        assertEquals("已完成 7 / 目标 30", chinese.getString(R.string.habit_target_progress_format, 7, 30))
        assertEquals("Unit: kg · Decimal places: 1", english.getString(R.string.metric_configuration_summary, "kg", 1))
        assertEquals("单位：kg · 小数位数：1", chinese.getString(R.string.metric_configuration_summary, "kg", 1))
        assertEquals("Today: 4294967294 / 2147483647", english.getString(R.string.notification_count_progress, 4_294_967_294L, Int.MAX_VALUE))
        assertEquals("今日进度：4294967294 / 2147483647", chinese.getString(R.string.notification_count_progress, 4_294_967_294L, Int.MAX_VALUE))
    }

    @Test
    fun chineseTimerFormatsPreserveArgumentOrderAndPadding() {
        val context = localizedContext("zh-CN")

        assertEquals(
            "下一个: 习惯 (5 分钟后)",
            context.getString(R.string.widget_focus_next_in, "习惯", "5 分钟")
        )
        assertEquals(
            "今日进度：1 / 4",
            context.getString(R.string.notification_count_progress, 1L, 4)
        )
        assertEquals(
            "还剩 03:07，是否放弃本次计时？",
            context.getString(R.string.dialog_discard_countdown_remaining, 3, 7)
        )
        assertEquals(
            "已计时 03:07，未达目标 5分钟，是否放弃本次计时？",
            context.getString(R.string.dialog_discard_countup_elapsed, 3, 7, 5)
        )
        assertEquals(
            "还剩 03:07 / 5 分钟",
            context.getString(R.string.timer_remaining_format, 3, 7, 5)
        )
        assertEquals(
            "已计时 03:07 / 5 分钟",
            context.getString(R.string.timer_elapsed_format, 3, 7, 5)
        )
        assertEquals(
            "还剩 03:07 / 5 分钟",
            context.getString(R.string.timer_remaining_paused_format, 3, 7, 5)
        )
        assertEquals(
            "已计时 03:07 / 5 分钟",
            context.getString(R.string.timer_elapsed_paused_format, 3, 7, 5)
        )
    }

    private fun localizedContext(languageTag: String): Context {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val configuration = Configuration(baseContext.resources.configuration).apply {
            setLocale(Locale.forLanguageTag(languageTag))
        }
        return baseContext.createConfigurationContext(configuration)
    }
}
