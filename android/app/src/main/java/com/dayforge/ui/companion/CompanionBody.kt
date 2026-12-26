package com.dayforge.ui.companion

/** The upright and curled poses have different skeletons. Only the head is shared. */
internal fun CastFrame.seated() {
    val sway = when {
        settling -> -13f * turn
        !cat && pose == "timer_saved" && (hurried || playful) -> 10f * lift + 3f * turn
        shy -> 9f
        flustered -> -9f * lift - if (cat) 0f else 8f * turn
        else -> 0f
    }
    if (cat) {
        val curve = "M37 85 C19 94 12 78 16 66 Q18 60 22 62"
        joint(angle = sway, px = 35f, py = 83f) {
            line(curve, ink, 12f)
            line(curve, fur, 7.5f)
            line("M14 70 L20 72 M15 77 L22 77", shade, 2.8f)
        }
    } else {
        // The panda keeps the reading book by its side, or the cushion beneath its tail.
        // Draw these behind the active paws so the count notebook remains unobscured.
        if (!focused && timerPose == "timer_pause") {
            oval(86f, 93f, 17f, 4.5f, teal, 1.8f)
            line("M80 94 Q90 97 99 93", mint, 1.5f)
        }
        joint(angle = -sway, px = 69f, py = 85f) {
            region("M63 88 Q83 81 76 64 C69 54 86 45 94 61 C104 82 89 96 63 88 Z", fur)
            region("M77 69 L76 64 Q82 58 92 59 L94 63 Q85 62 77 69 Z M76 77 Q85 74 96 78 L92 84 Q84 80 73 82 Z", shade, 0f)
        }
        if (!focused && timerPose == "timer_focus") {
            joint(45f, -4f, -83f, 52f, 83f, .46f) { cover() }
        }
    }
    region("M28 84 Q25 69 39 53 L65 53 Q78 66 76 85 Q74 94 51 94 Q31 94 28 84 Z", if (cat) fur else shade)
    region("M35 63 L68 63 L65 87 Q51 94 38 87 Z", if (cat) teal else ink, 1.8f)
    oval(33f, 89f, 10f, 6.2f, pawColor, 2f)
    oval(70f, 89f, 10f, 6.2f, pawColor, 2f)
    region("M33 61 Q51 68 69 61 L69 69 Q63 73 56 72 L50 82 L45 72 Q34 71 33 61 Z", pine, 1.9f)
    line("M38 66 Q51 71 64 66", teal, 2.6f)
}

internal fun CastFrame.resting() {
    region("M5 79 C4 64 24 56 51 58 C87 58 101 67 99 81 Q96 96 53 97 Q6 97 5 79 Z", teal)
    line("M9 79 C12 93 85 99 95 80", pine, 3.2f)
    line("M17 85 Q38 95 76 89", mint, 1.8f)
    // Keep every pause recognisably restful. The same two paws stay folded,
    // cradle a book, or shelter the muzzle until a question draws the head out.
    val shelter = if (shy && !asking) 1f else if (shy) 1f - turn else 0f
    val chin = when {
        hurried -> -3f
        terse -> 3f
        shy -> 2f * shelter
        else -> 0f
    }
    if (cat) {
        region("M23 73 C22 52 51 25 77 42 C96 54 96 77 78 83 C63 88 40 83 23 73 Z", fur)
        region("M65 39 L69 48 L73 41 M75 42 L75 54 L82 47 M83 49 L82 60 L87 54", shade, 0f)
        joint(-12f, 15f + chin - motion, -9f, 52f, 43f, .84f) { head() }
        val curl = when {
            playful -> 14f
            gentle -> 9f
            shy -> 26f * shelter
            else -> 0f
        }
        joint(angle = curl - 7f * motion, px = 80f, py = 65f) {
            val curled = "M83 64 Q82 84 49 78"
            line(curled, ink, 15f)
            line(curled, fur, 10.5f)
            line("M63 75 L60 83 M69 75 L70 82", shade, 3f)
        }
        when {
            calm -> {
                oval(29f, 79f, 8f, 5.4f, pawColor, 2f)
                oval(46f, 79f, 8f, 5.4f, pawColor, 2f)
            }
            hurried -> {
                oval(24f, 78f, 9f, 5.4f, pawColor, 2f)
                joint(angle = -30f, px = 46f, py = 72f) { oval(46f, 72f, 9f, 6f, pawColor, 2f) }
            }
            playful -> {
                oval(30f, 80f, 8f, 5f, pawColor, 2f)
                oval(53f, 73f, 6.5f, 7f, pawColor, 2f)
                oval(53f, 75f, 3.2f, 2.2f, coral)
                for (x in 50..56 step 3) oval(x.toFloat(), 71f, 1.1f, 1.4f, coral)
            }
            gentle -> {
                oval(33f, 78f, 13f, 6f, pawColor, 2f)
                oval(47f, 81f, 11f, 5f, pawColor, 2f)
            }
            terse -> oval(36f, 79f, 12f, 4.5f, pawColor, 2f)
            else -> {
                oval(29f, 80f - 8f * shelter, 9f, 5.4f, pawColor, 2f)
                oval(44f, 80f - 9f * shelter, 8f, 5f, pawColor, 2f)
            }
        }
    } else {
        // The panda leans its cheek into the striped tail and leaves the diary on its lap.
        region("M30 76 Q17 59 49 47 Q81 45 87 70 Q92 84 66 86 L38 83 Z", shade)
        joint(4f - 2f * motion, 9f + chin + 1.8f * motion, -11f - 3f * motion, 52f, 43f, .91f) { head() }
        joint(angle = -3f * motion, px = 38f, py = 78f) {
            region("M49 79 Q14 92 10 62 C8 39 30 41 32 54 Q30 68 51 66 Z", fur)
            region("M12 55 Q20 60 31 55 L32 62 Q24 68 12 62 Z M18 74 L25 65 L33 68 L28 80 Z", shade, 0f)
        }
        val tilt = when {
            calm || terse -> 0f
            hurried -> 13f
            playful -> -10f
            gentle -> -5f
            else -> 5f
        }
        val height = when {
            shy -> -14f * shelter
            terse -> 3f
            gentle -> -5f
            else -> 0f
        }
        joint(9f, -3f + height, tilt, 52f, 83f, .83f) {
            cover()
            val hold = when {
                gentle -> 10f
                terse -> 4f
                else -> 0f
            }
            oval(31f + hold, 80f + motion, 9f, 6f, pawColor, 2f)
            if (!playful) oval(73f - hold, (if (hurried) 73f else 80f) + motion, 9f, 6f, pawColor, 2f)
        }
        if (playful) paw(false, 79f, 61f + motion)
    }
}

/** The wrists are separate joints. A paw holding a prop follows that prop. */
internal fun CastFrame.paw(left: Boolean, x: Float, y: Float, pads: Boolean = false) {
    val shoulder = if (left) 31f else 73f
    bar(shoulder, 66f, x, y, ink, 14.2f)
    bar(shoulder, 66f, x, y, armColor, 10f)
    oval(x, y, 7.2f, if (pads) 8.2f else 5.8f, pawColor, 1.9f)
    if (pads) {
        oval(x, y + 1.7f, 3.4f, 2.5f, coral)
        oval(x - 3f, y - 2.6f, 1.4f, 1.6f, coral)
        oval(x, y - 4f, 1.4f, 1.6f, coral)
        oval(x + 3f, y - 2.6f, 1.4f, 1.6f, coral)
    }
}

internal fun CastFrame.handsAndProps() {
    when {
        settling -> finishGroup()
        focused -> {
            if (!cat) joint(27f, -4f, -83f, 52f, 83f, .6f) { cover() }
            val x = if (!cat) motion * 2f else 0f
            paw(true, 36f + x, 78f - motion)
            paw(false, 66f + x, 78f - if (asking && terse) 5f * lift else 0f)
        }
        // A read in progress keeps its source's tool. Only count_mark can change it.
        counting && cat -> abacus()
        counting -> ledger()
        pose == "undone" || pose == "unchanged" || pose == "abandoned" -> {
            // Return to a closed, unmarked book. No wave, point or raised paw.
            val y = if (pose == "undone") 8f * (1f - turn) else 0f
            joint(y = -y) {
                cover()
                if (pose == "undone") {
                    bar(33f, 77f, 67f, 77f, ink, 7f)
                    bar(33f, 77f, 58f, 77f, gold, 3.5f)
                    bar(59f, 77f, 67f, 77f, pine, 4f)
                }
                paw(true, 28f, 81f)
                paw(false, 77f, 81f)
            }
        }
        working || concern || undo -> journal()
        pose == "timer_saved" -> {
            if (cat) {
                joint(y = 79f, x = 52f, angle = 90f, px = 0f, py = 0f, zoom = .9f) {
                    hourglass(0f, 0f, 1f)
                }
            } else cover()
            paw(true, 29f, 76f - lift * 5f)
            paw(false, 75f, 76f - lift * 5f)
        }
        pose == "metric_saved" -> {
            region("M33 66 L69 66 L69 93 L33 93 Z", light)
            bar(40f, 72f, 61f, 72f, teal, 4f)
            line("M40 79 L62 79 M40 85 L56 85", shade, 2f)
            paw(true, 33f, 81f)
            paw(false, 69f, 81f)
        }
        else -> {
            val height = if (shy && !asking) 60f else if (asking && terse) 71f else 77f
            paw(true, 42f, height)
            paw(false, if (gentle) 56f else 62f, height - if (playful && asking) 10f else 0f)
        }
    }
}

private fun CastFrame.finishGroup() {
    val drop = 8f * turn
    joint(y = drop - 8f, angle = if (playful) 6f * turn else 0f) { cover() }
    when {
        hurried -> {
            // One sweep, from the brow towards the ear. No looping or reminder.
            val wipe = beat(.09f, .8f)
            paw(true, 32f, 77f + drop)
            paw(false, 54f + 27f * wipe, 37f - 9f * lift + 10f * turn)
            line("M87 36 Q91 31 90 27 M91 40 L97 37", teal, 2.5f)
        }
        playful -> {
            paw(true, 36f, 81f)
            if (cat) {
                bookmark(76f, 70f)
                paw(false, 82f - 9f * lift, 56f + 12f * lift)
            } else paw(false, 77f - 6f * lift, 57f - 8f * lift)
        }
        calm -> {
            if (cat) {
                // The cap meets the pencil on the closed journal.
                bar(27f, 78f, 76f, 78f, ink, 8f)
                bar(27f, 78f, 66f, 78f, gold, 4.5f)
                bar(65f + 9f * (1f - turn), 78f, 76f, 78f, teal, 5f)
            }
            paw(true, if (cat) 35f else 43f + 6f * turn, 73f + drop)
            paw(false, if (cat) 72f else 59f - 6f * turn, if (cat) 74f + drop else 65f + drop)
        }
        gentle -> {
            paw(true, 46f - turn * 16f, 73f + drop)
            paw(false, 58f + turn * 16f, 73f + drop)
        }
        else -> {
            val y = if (shy) 63f + 16f * turn else 76f + drop
            paw(true, 36f, y)
            paw(false, 68f, y)
        }
    }
}
