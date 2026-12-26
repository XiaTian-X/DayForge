package com.dayforge.ui.companion

/** A permanent leaf stays on the cover, separate from the temporary gold tab.
 * When both paws are occupied the closed book rests on the mat. */
internal fun CastFrame.wornBookmark() {
    val holding = !paused && !focused && (reading || working || concern || undo || settling ||
        pose == "timer_saved" && !cat || pose == "undone")
    val desk = !holding || cat && counting
    if (desk) {
        joint(x = if (cat) 21f else 80f, y = 88f, angle = if (cat) -8f else 6f, px = 0f, py = 0f) {
            region("M-15 -5 Q-17 -5 -17 0 Q-17 6 -14 6 H14 V-5 Z", teal, 1.8f)
            bar(-11f, 1f, 13f, 1f, cream, 3f)
        }
    }
    val x = when {
        desk && cat -> 21f
        desk -> 92f
        cat -> 25f
        counting -> 82f
        else -> 88f
    }
    val y = if (desk) 87f else if (cat) 89f else 84f
    joint(x, y, if (cat) -10f else 72f, 0f, 0f) {
        if (!cat) bar(-8f, 3f, -12f, 8f, pine, 3f)
        region("M-9 4 Q-11 -8 10 -7 Q8 9 -9 4 Z", mint, 2f)
        line("M-11 6 L4 -3", pine, 2f)
    }
}

/** One beat with the original written check, abacus bead, notebook tap or hourglass.
 * The bookmark moves to a different page. No second clock, ribbon award or success tick. */
internal fun CastFrame.markNode(stage: GrowthStage) {
    if (!added && !counted && pose != "timer_saved") return
    val page = when (stage) {
        GrowthStage.FIRST -> -12f
        GrowthStage.HALF -> 0f
        GrowthStage.REACHED -> 12f
        GrowthStage.TODAY_PART, GrowthStage.TODAY_ALL -> 0f
        else -> return
    }
    val slip = when {
        hurried -> 9f * (1f - turn) - 4f * lift
        playful -> -6f * lift
        shy -> if (cat) -7f * (1f - turn) else 7f * (1f - turn)
        gentle -> 3f * (1f - turn)
        else -> 0f
    }
    val liftPage = if (playful) 6f * lift else if (gentle) 1.6f * lift else 0f
    joint(52f + slip, 94f + (1f - turn) * 12f - liftPage,
        when { calm -> -4f * (1f - turn); hurried -> -slip * 1.8f; playful -> 9f * lift; else -> 0f },
        0f, 0f) {
        if (stage == GrowthStage.TODAY_ALL) {
            region("M-19 -2 H19 V9 H-19 Z", teal, 1.8f)
            region("M-19 -5 H19 V6 H-19 Z", mint, 1.6f)
        }
        region("M-19 -8 H19 V3 H-19 Z", light, 1.8f)
        if (stage == GrowthStage.TODAY_PART || stage == GrowthStage.TODAY_ALL) {
            line("M-13 -4 H4 M-13 -1 H-3", pine, 1.5f)
            if (stage == GrowthStage.TODAY_PART) region("M7 -10 H18 V0 L7 -4 Z", coral, 1.8f)
        } else {
            joint(page * turn, 0f, px = 0f, py = 0f) {
                region("M-5 -11 H5 V9 L0 5 L-5 9 Z", gold, 1.8f)
                bar(-2f, -6f, 2f, -6f, light, 1.6f)
            }
        }
    }
}
