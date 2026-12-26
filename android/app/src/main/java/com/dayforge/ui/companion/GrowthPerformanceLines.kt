package com.dayforge.ui.companion

import androidx.annotation.StringRes
import com.dayforge.R
import com.dayforge.data.companion.CompanionActor
import com.dayforge.data.companion.CompanionTemperament

/** A built-in actor's optional aside. The caller owns all facts, controls and announcements. */
@StringRes
internal fun growthLine(
    actor: CompanionActor, temperament: CompanionTemperament, stage: GrowthStage
): Int? {
    val script = when (stage) {
        GrowthStage.OPEN -> GrowthScript.OPEN
        GrowthStage.FIRST -> GrowthScript.FIRST
        GrowthStage.HALF -> GrowthScript.HALF
        GrowthStage.REACHED -> GrowthScript.REACHED
        GrowthStage.TODAY_EMPTY -> GrowthScript.TODAY_EMPTY
        GrowthStage.TODAY_PART -> GrowthScript.TODAY_PART
        GrowthStage.TODAY_ALL -> GrowthScript.TODAY_ALL
        GrowthStage.CORRECTED -> GrowthScript.CORRECTED
    }
    val pair = when (temperament) {
        CompanionTemperament.CALM -> script.calm
        CompanionTemperament.HURRIED -> script.hurried
        CompanionTemperament.PLAYFUL -> script.playful
        CompanionTemperament.GENTLE -> script.gentle
        CompanionTemperament.SHY -> script.shy
        CompanionTemperament.QUIET, CompanionTemperament.TACITURN -> return null
    }
    return when (actor) {
        CompanionActor.CAT -> pair.cat
        CompanionActor.PANDA -> pair.panda
    }
}

private class PairOfLines(@param:StringRes val cat: Int, @param:StringRes val panda: Int)

private enum class GrowthScript(
    val calm: PairOfLines,
    val hurried: PairOfLines,
    val playful: PairOfLines,
    val gentle: PairOfLines,
    val shy: PairOfLines
) {
    OPEN(
        PairOfLines(R.string.growth_open_calm_cat, R.string.growth_open_calm_panda),
        PairOfLines(R.string.growth_open_hurried_cat, R.string.growth_open_hurried_panda),
        PairOfLines(R.string.growth_open_playful_cat, R.string.growth_open_playful_panda),
        PairOfLines(R.string.growth_open_gentle_cat, R.string.growth_open_gentle_panda),
        PairOfLines(R.string.growth_open_shy_cat, R.string.growth_open_shy_panda)
    ),
    FIRST(
        PairOfLines(R.string.growth_first_calm_cat, R.string.growth_first_calm_panda),
        PairOfLines(R.string.growth_first_hurried_cat, R.string.growth_first_hurried_panda),
        PairOfLines(R.string.growth_first_playful_cat, R.string.growth_first_playful_panda),
        PairOfLines(R.string.growth_first_gentle_cat, R.string.growth_first_gentle_panda),
        PairOfLines(R.string.growth_first_shy_cat, R.string.growth_first_shy_panda)
    ),
    HALF(
        PairOfLines(R.string.growth_half_calm_cat, R.string.growth_half_calm_panda),
        PairOfLines(R.string.growth_half_hurried_cat, R.string.growth_half_hurried_panda),
        PairOfLines(R.string.growth_half_playful_cat, R.string.growth_half_playful_panda),
        PairOfLines(R.string.growth_half_gentle_cat, R.string.growth_half_gentle_panda),
        PairOfLines(R.string.growth_half_shy_cat, R.string.growth_half_shy_panda)
    ),
    REACHED(
        PairOfLines(R.string.growth_reached_calm_cat, R.string.growth_reached_calm_panda),
        PairOfLines(R.string.growth_reached_hurried_cat, R.string.growth_reached_hurried_panda),
        PairOfLines(R.string.growth_reached_playful_cat, R.string.growth_reached_playful_panda),
        PairOfLines(R.string.growth_reached_gentle_cat, R.string.growth_reached_gentle_panda),
        PairOfLines(R.string.growth_reached_shy_cat, R.string.growth_reached_shy_panda)
    ),
    TODAY_EMPTY(
        PairOfLines(R.string.growth_today_empty_calm_cat, R.string.growth_today_empty_calm_panda),
        PairOfLines(R.string.growth_today_empty_hurried_cat, R.string.growth_today_empty_hurried_panda),
        PairOfLines(R.string.growth_today_empty_playful_cat, R.string.growth_today_empty_playful_panda),
        PairOfLines(R.string.growth_today_empty_gentle_cat, R.string.growth_today_empty_gentle_panda),
        PairOfLines(R.string.growth_today_empty_shy_cat, R.string.growth_today_empty_shy_panda)
    ),
    TODAY_PART(
        PairOfLines(R.string.growth_today_part_calm_cat, R.string.growth_today_part_calm_panda),
        PairOfLines(R.string.growth_today_part_hurried_cat, R.string.growth_today_part_hurried_panda),
        PairOfLines(R.string.growth_today_part_playful_cat, R.string.growth_today_part_playful_panda),
        PairOfLines(R.string.growth_today_part_gentle_cat, R.string.growth_today_part_gentle_panda),
        PairOfLines(R.string.growth_today_part_shy_cat, R.string.growth_today_part_shy_panda)
    ),
    TODAY_ALL(
        PairOfLines(R.string.growth_today_all_calm_cat, R.string.growth_today_all_calm_panda),
        PairOfLines(R.string.growth_today_all_hurried_cat, R.string.growth_today_all_hurried_panda),
        PairOfLines(R.string.growth_today_all_playful_cat, R.string.growth_today_all_playful_panda),
        PairOfLines(R.string.growth_today_all_gentle_cat, R.string.growth_today_all_gentle_panda),
        PairOfLines(R.string.growth_today_all_shy_cat, R.string.growth_today_all_shy_panda)
    ),
    CORRECTED(
        PairOfLines(R.string.growth_corrected_calm_cat, R.string.growth_corrected_calm_panda),
        PairOfLines(R.string.growth_corrected_hurried_cat, R.string.growth_corrected_hurried_panda),
        PairOfLines(R.string.growth_corrected_playful_cat, R.string.growth_corrected_playful_panda),
        PairOfLines(R.string.growth_corrected_gentle_cat, R.string.growth_corrected_gentle_panda),
        PairOfLines(R.string.growth_corrected_shy_cat, R.string.growth_corrected_shy_panda)
    ),
}
