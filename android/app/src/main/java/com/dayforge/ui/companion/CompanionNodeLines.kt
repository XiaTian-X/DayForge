package com.dayforge.ui.companion

import android.content.res.Resources
import com.dayforge.R
import com.dayforge.data.companion.CompanionActor
import com.dayforge.data.companion.CompanionTemperament

/** No user text, progress figures, goals or rewards come from a personality. */
internal fun nodeLine(resources: Resources, actor: CompanionActor?, style: CompanionTemperament?,
    activity: CompanionActivity, stage: GrowthStage): String? {
    val prop = when (stage) {
        GrowthStage.FIRST -> R.string.node_first
        GrowthStage.HALF -> R.string.node_half
        GrowthStage.REACHED -> R.string.node_reached
        GrowthStage.TODAY_PART -> R.string.node_part
        GrowthStage.TODAY_ALL -> R.string.node_all
        else -> return null
    }
    if (actor == null) return null
    val cat = actor == CompanionActor.CAT
    val script = when (activity) {
        CompanionActivity.CHECK -> if (cat) NodeScript.CAT_CHECK else NodeScript.PANDA_CHECK
        CompanionActivity.COUNT -> if (cat) NodeScript.CAT_COUNT else NodeScript.PANDA_COUNT
        CompanionActivity.TIMER -> if (cat) NodeScript.CAT_TIMER else NodeScript.PANDA_TIMER
        CompanionActivity.METRIC -> return null
    }
    val line = when (style) {
        CompanionTemperament.CALM -> script.calm
        CompanionTemperament.HURRIED -> script.hurried
        CompanionTemperament.PLAYFUL -> script.playful
        CompanionTemperament.GENTLE -> script.gentle
        CompanionTemperament.SHY -> script.shy
        else -> return null
    }
    return resources.getString(line, resources.getString(prop))
}

private enum class NodeScript(val calm: Int, val hurried: Int, val playful: Int, val gentle: Int, val shy: Int) {
    CAT_CHECK(
        R.string.node_cat_check_calm,
        R.string.node_cat_check_hurried,
        R.string.node_cat_check_playful,
        R.string.node_cat_check_gentle,
        R.string.node_cat_check_shy),
    PANDA_CHECK(
        R.string.node_panda_check_calm,
        R.string.node_panda_check_hurried,
        R.string.node_panda_check_playful,
        R.string.node_panda_check_gentle,
        R.string.node_panda_check_shy),
    CAT_COUNT(
        R.string.node_cat_count_calm,
        R.string.node_cat_count_hurried,
        R.string.node_cat_count_playful,
        R.string.node_cat_count_gentle,
        R.string.node_cat_count_shy),
    PANDA_COUNT(
        R.string.node_panda_count_calm,
        R.string.node_panda_count_hurried,
        R.string.node_panda_count_playful,
        R.string.node_panda_count_gentle,
        R.string.node_panda_count_shy),
    CAT_TIMER(
        R.string.node_cat_timer_calm,
        R.string.node_cat_timer_hurried,
        R.string.node_cat_timer_playful,
        R.string.node_cat_timer_gentle,
        R.string.node_cat_timer_shy),
    PANDA_TIMER(
        R.string.node_panda_timer_calm,
        R.string.node_panda_timer_hurried,
        R.string.node_panda_timer_playful,
        R.string.node_panda_timer_gentle,
        R.string.node_panda_timer_shy)
}
