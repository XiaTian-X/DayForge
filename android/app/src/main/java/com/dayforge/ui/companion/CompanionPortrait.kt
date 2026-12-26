package com.dayforge.ui.companion

import androidx.compose.ui.graphics.Color

private val eyes = floatArrayOf(37f, 67f)

/** Both clerks wear green. The tabby's sharp ears, muzzle and whiskers and
 * the red panda's rounded ears, face mask and brow patches stay with the actor. */
internal fun CastFrame.head() {
    val glance = if (asking) turn else 0f
    val bashful = shy && !settling && !paused
    val tuck = if (bashful) 1f - .7f * glance else 0f
    val nod = when {
        asking && terse -> 5f * lift
        asking && !cat -> 3f * lift
        settling -> -2f * lift
        flustered -> -3f * lift
        working && hurried -> -4f * lift
        working && shy -> 3f * (1f - turn)
        working && gentle -> 2f * lift
        working && terse -> 3f * lift
        else -> 0f
    }
    val tilt = when {
        concern -> when {
            calm -> 0f
            hurried -> if (cat) -8f else 8f
            playful -> 5f
            gentle -> -5f
            terse -> 2f
            shy -> -10f
            else -> if (cat) -6f else 4f
        }
        shy -> -12f * tuck + 4f * glance
        flustered -> if (cat) 9f - 15f * lift else -9f + 13f * lift
        hurried -> if (cat) -4f else 4f
        playful -> if (cat) 10f + 4f * lift else -10f - 4f * lift
        gentle -> -5f - 3f * glance
        terse -> if (asking) 2f else -2f
        calm && paused -> 3.5f
        else -> 0f
    }
    val lean = when {
        paused -> 0f
        shy -> if (cat) -5f * tuck else 6f * tuck
        flustered -> if (cat) 4f else -4f
        gentle -> -2.5f * glance
        else -> 0f
    }
    val shift = when {
        paused -> -2.4f * glance
        concern -> if (cat) -1f else 3f
        bashful -> 6f * tuck
        settling -> 4f * turn
        asking -> -3f * glance
        flustered -> 2f
        calm -> -2f
        playful -> 2.5f
        working -> 1.5f
        else -> 0f
    }
    val sway = if (!cat && focused) motion else 0f
    joint(lean + 2f * sway, shift + nod - 2f * sway, tilt + 4f * sway, 52f, 45f) {
        if (cat) tabby() else redPanda()
        expression()
        if (flustered) {
            joint(y = 4f * turn) {
                region("M83 25 Q82 22 80 25 C76 30 73 34 75 38 C77 43 86 42 87 36 Q88 33 83 25 Z",
                    Color(0xff85daeb), 1.8f)
                line("M78 34 Q77 36 80 37", light, 1.8f)
            }
        }
    }
}

private fun CastFrame.tabby() {
    region("M20 38 C16 20 40 15 54 17 C73 16 86 26 84 42 C89 56 71 67 52 67 C31 67 15 56 20 38 Z", fur)
    val perk = when {
        asking -> 11f * turn
        paused -> 3f * motion
        focused -> 16f * motion
        else -> 0f
    }
    val fold = if (shy) 15f else if (terse) 5f else 0f
    joint(y = (fold - perk).coerceAtLeast(0f) * .17f, angle = -fold + perk, px = 26f, py = 29f) {
        region("M20 36 L18 10 Q18 6 22 8 L41 20 Q34 30 20 36 Z", fur, 0f)
        line("M20 35 L18 10 Q18 6 22 8 L40 19", ink, 2.3f)
        region("M23 14 L34 21 L24 27 Z", coral, 0f)
    }
    val rightFold = if (playful) 17f else fold
    joint(y = (rightFold - perk * .55f).coerceAtLeast(0f) * .21f, angle = rightFold - perk * .55f, px = 77f, py = 29f) {
        region("M64 20 L82 8 Q86 6 86 10 L84 37 Q69 29 64 20 Z", fur, 0f)
        line("M65 19 L82 8 Q86 6 86 10 L84 36", ink, 2.3f)
        region("M81 14 L70 21 L80 27 Z", coral, 0f)
    }
    region("M41 20 Q44 18 48 19 L48 30 Q45 32 41 20 Z M53 19 Q56 18 61 20 L56 28 Q53 31 53 19 Z", shade, 0f)
    region("M21 34 L31 38 L21 39 Z M83 34 L73 38 L83 39 Z", shade, 0f)
    region("M34 53 C34 45 43 41 51 45 C61 42 71 47 70 55 C67 66 37 66 34 53 Z", cream, 0f)
    line("M26 46 L14 44 M26 50 L13 52 M78 46 L90 44 M78 50 L91 52", ink, 1.8f)
}

private fun CastFrame.redPanda() {
    region("M17 42 Q11 33 23 25 Q32 14 52 15 Q74 14 82 27 Q92 35 86 43 L89 47 L85 51 L88 54 L79 57 Q68 68 52 67 Q31 68 24 59 L15 55 L19 51 L14 48 Z", fur)
    val fold = when {
        shy -> 15f
        asking -> -10f * turn
        playful -> -8f
        else -> 0f
    }
    joint(y = .22f * fold.coerceAtLeast(0f), angle = -fold, px = 26f, py = 29f) {
        region("M19 34 Q8 12 20 8 Q27 4 41 18 L19 34 Z", cream, 0f)
        line("M19 34 Q8 12 20 8 Q27 4 41 17", ink, 2.3f)
        region("M21 26 Q16 8 28 14 L35 19 Q25 19 21 26 Z", shade, 0f)
    }
    joint(y = if (playful) 4f else .22f * fold.coerceAtLeast(0f), angle = if (playful) 17f else fold, px = 78f, py = 29f) {
        region("M63 18 Q78 4 85 8 Q96 13 85 35 Z", cream, 0f)
        line("M64 17 Q78 4 85 8 Q96 13 85 34", ink, 2.3f)
        region("M70 19 Q87 6 84 26 Q79 19 70 19 Z", shade, 0f)
    }
    region("M20 47 C24 37 34 37 41 44 C46 50 49 43 52 44 Q57 44 60 47 C66 40 79 36 84 47 Q85 55 73 59 C62 67 43 66 29 59 Q21 54 20 47 Z", cream, 0f)
    val brow = when {
        concern -> -22f
        flustered -> 20f
        terse -> 14f
        else -> 0f
    }
    joint(y = if (hurried) -3f else 0f, angle = brow, px = 36f, py = 31f) {
        region("M28 33 Q31 26 39 27 Q45 29 41 33 Q34 32 30 35 Z", cream, 0f)
    }
    joint(y = if (playful || hurried) -3f else 0f, angle = -brow, px = 68f, py = 31f) {
        region("M62 32 Q62 26 69 27 Q75 28 76 34 Q70 32 65 34 Z", cream, 0f)
    }
}

private fun CastFrame.expression() {
    val down = (working || (!cat && concern)) && !asking && !pleased
    val gazeY = when {
        asking -> 1.5f - 3f * turn
        down -> 2f
        concern -> -1f
        else -> 0f
    }
    val gazeX = when {
        shy && asking -> -3f + 4f * turn
        shy && !pleased -> -2f
        focused && cat -> 2f
        playful && !asking -> 1.5f
        else -> 0f
    }
    val blush = if (shy) 6.7f else if (gentle) 5.5f else 4.4f
    for (eye in eyes) {
        val cheek = if (eye < 52f) -7f else 7f
        if (!terse && !concern) oval(eye + cheek, 49f, blush, if (shy) 3.6f else 2.2f, coral)
        if (shy) joint(x = eye + cheek, y = 49f) {
            line("M-3 -1 L-4 1 M1 -1 L0 1 M5 -1 L4 1", shade, 1.15f)
        }
        val right = eye > 52f
        val sleeping = paused && !asking
        val shut = sleeping || (focused && cat && motion > .65f) || (shy && asking && turn < .4f)
        joint(eye + gazeX, 41f + gazeY) {
            when {
                shut || (settling && (hurried || calm)) ->
                    line("M-5 0 Q0 5 5 0", ink, 2.5f)
                concern -> {
                    oval(0f, 1f, 2.8f, 3.6f, ink)
                    line(if (right) "M-4 -6 L4 -3" else "M-4 -3 L4 -6", ink, 2f)
                }
                (playful && right) || (pleased && !terse && !shy) ->
                    line("M-5 1 Q0 -5 5 1", ink, 2.5f)
                gentle -> line("M-5 1 Q-1 -3 5 0", ink, 2.6f)
                terse -> {
                    line("M-4 -1 L4 -1", ink, 2f)
                    oval(0f, .6f, 2f, 2f, ink)
                }
                else -> {
                    val wide = hurried && !paused
                    val radius = if (wide) 4.6f else if (shy) 3.8f else 3.1f
                    oval(0f, 0f, radius, if (calm) 3.1f else radius + .75f, ink)
                    oval(-.8f, -1.25f, if (wide) 1.6f else 1.15f, 1.15f, light)
                    if (calm) line("M-4 -4 L4 -4", ink, 1.5f)
                }
            }
        }
    }
    region(if (cat) "M47 47 Q52 44 57 47 L52 51 Z" else "M46 47 Q52 44 58 47 Q57 52 52 52 Q47 52 46 47 Z", ink, 0f)
    when {
        paused && !asking && hurried -> oval(52f, 55f, 2.3f, 2.5f, ink)
        paused && !asking && (gentle || playful) -> line("M47 53 Q52 59 57 53", ink, 1.9f)
        (paused && !asking) || concern || terse -> line("M49 55 L55 55", ink, 1.7f)
        flustered || (hurried && settling) -> oval(52f, 56f, 2.4f, 2.6f, ink)
        playful || (hurried && asking) -> {
            region("M46 53 Q52 55 58 53 Q57 60 52 60 Q47 60 46 53 Z", ink, 0f)
            oval(52f, 57.5f, 3.5f, 1.65f, coral)
        }
        cat -> line("M52 51 Q52 56 47 54 M52 52 Q54 57 58 53", ink, 1.75f)
        else -> line("M48 54 Q52 58 56 54", ink, 1.85f)
    }
}
