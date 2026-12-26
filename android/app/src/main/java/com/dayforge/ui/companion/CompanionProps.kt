package com.dayforge.ui.companion

/** Operations keep their own props. The timer is an emblem, never a second progress meter. */
internal fun CastFrame.hourglass(x: Float, y: Float, size: Float) {
    joint(x, y, px = 0f, py = 0f, zoom = size) {
        region("M-13 -17 C-13 -5 -3 -5 -3 0 C-3 6 -13 6 -13 17 H13 C13 5 3 5 3 0 C3 -5 13 -5 13 -17 Z", light, 2.4f)
        region("M-9 -12 H9 Q8 -8 0 -4 Q-7 -8 -9 -12 Z M-9 15 L0 8 L9 15 Z", gold, 0f)
        bar(0f, -1.5f, 0f, 4f, gold, 2.4f)
        bar(-12f, -18f, 12f, -18f, ink, 8f)
        bar(-12f, -18f, 12f, -18f, pine, 4f)
        bar(-12f, 18f, 12f, 18f, ink, 8f)
        bar(-12f, 18f, 12f, 18f, teal, 4f)
    }
}

internal fun CastFrame.cover() {
    region("M24 73 Q24 69 30 69 H79 V89 Q79 93 74 93 H30 Q24 93 24 87 Z", pine)
    region("M27 84 H76 V89 H30 Q27 89 27 84 Z", cream, 0f)
    region("M24 74 Q24 69 31 69 H79 V84 H31 Q24 84 24 88 Z", teal, 1.8f)
    line("M33 71 V81", mint, 1.8f)
}

internal fun CastFrame.bookmark(x: Float, y: Float) {
    joint(x, y) {
        region("M-4 -10 H4 V7 L0 3 L-4 7 Z", mint, 1.6f)
        oval(0f, -5f, 1.6f, 1.6f, pine)
    }
}

private fun CastFrame.openBook() {
    if (juggling) {
        val skew = if (hurried) -12f + 6f * lift else -4f
        joint(-2f, -5f, skew, 52f, 78f) { cover() }
    }
    region("M17 68 Q31 63 52 72 Q69 63 87 68 L88 94 Q68 89 52 97 Q35 89 16 94 Z", teal)
    region("M20 68 Q34 64 51 72 V92 Q33 85 20 89 Z M53 72 Q73 64 84 68 V89 Q68 85 53 92 Z", light, 1.4f)
    region("M46 72 L50 73 V90 L46 88 Z M54 73 L59 71 V88 L54 90 Z", cream, 0f)
    if (cat && playful) bookmark(69f, 67f)
    // The loose cap rests on the binding, never across the blank writing area.
    if (calm && cat) bar(65f, 90f, 73f, 90f, pine, 3.5f)
}

private fun CastFrame.pencil(tipX: Float, tipY: Float, tilt: Float, capped: Boolean) {
    // Leave room for the eraser at the leftmost stroke with the timer beside the book.
    joint(tipX, tipY, tilt, 0f, 0f, .70f) {
        region("M0 0 L-10 -2 L-36 -21 Q-39 -24 -32 -28 L-5 -9 Z", gold, 1.9f)
        region("M0 0 L-10 -2 L-5 -9 Z", cream, 1.35f)
        region("M0 0 L-5 -1 L-2 -5 Z", ink, 0f)
        region("M-36 -21 Q-39 -24 -32 -28 L-28 -25 L-33 -19 Z", coral, 1.4f)
        if (capped) {
            bar(-8f, -6f, 0f, 0f, ink, 11f)
            bar(-8f, -6f, 0f, 0f, pine, 7f)
        }
    }
}

internal fun CastFrame.journal() {
    val reach = when {
        shy && !concern && !added -> -7f + if (asking) 6f * turn else 0f
        gentle -> -2f
        else -> 0f
    }
    val angle = when {
        flustered -> if (cat) 5f else -8f + 5f * turn
        playful -> -3f
        gentle && asking -> -4f * turn
        calm -> 4f * (1f - turn)
        else -> 0f
    }
    joint(y = reach, angle = angle, px = 52f, py = 80f) {
        openBook()
        if (added && progress >= .33f) {
            // A single stroke follows the nib only after the check receipt.
            bar(31f, 81f, 31f + 12f * beat(.33f, .6f), 81f - 3f * beat(.33f, .6f), pine, 3.4f)
        }
        when {
            writing || added || undo || reading -> {
                val touch = if (added) beat(0f, .33f) - beat(.6f, .88f) else 0f
                val trace = if (added) beat(.33f, .6f) else 0f
                val tipX = if (added) 31f + 12f * trace else 43f
                val tipY = 63f + 18f * touch - 3f * trace - motion * 3f - if (reading) 5f * turn else 0f
                val tilt = when {
                    undo -> 14f * turn
                    reading -> -12f * turn
                    writing -> 6f * motion
                    else -> -6f * lift
                }
                // Support the pencil from behind. Only the gripping digit
                // crosses the shaft, so the point and the eraser stay distinct.
                val angleRad = Math.toRadians(tilt.toDouble())
                val dx = kotlin.math.cos(angleRad).toFloat()
                val dy = kotlin.math.sin(angleRad).toFloat()
                val gripX = tipX - 14f * dx + 9f * dy
                val gripY = tipY - 14f * dy - 9f * dx
                paw(true, gripX, gripY + 1f)
                pencil(tipX, tipY, tilt, undo)
                oval(gripX, gripY, 2.9f, 3.8f, pawColor, 1.3f)
            }
            asking && terse -> paw(true, 34f + 7f * turn, 78f)
            else -> paw(true, 23f, 77f)
        }
        if (added && !cat) {
            val wave = beat(.52f, .85f)
            val bend = 4f * wave * (1f - wave)
            paw(false, 80f + 7f * bend, 78f - wave * 29f, pads = true)
        } else if (flustered && cat && writing) {
            paw(false, 78f, 72f - 41f * lift)
        } else {
            paw(false, if (gentle) 74f - 4f * lift else 80f, 77f + motion)
        }
    }
}

internal fun CastFrame.abacus() {
    if (juggling || shy) joint(-3f, if (shy) -14f else -9f, -6f, 52f, 80f) { cover() }
    val tilt = when {
        calm -> 4f * (1f - turn)
        flustered -> -6f + 3f * turn
        playful -> 4f
        else -> 0f
    }
    joint(y = if (shy) -6f else 0f, angle = tilt, px = 52f, py = 80f) {
        region("M22 64 H82 Q85 64 85 67 V92 Q85 95 82 95 H22 Q19 95 19 92 V67 Q19 64 22 64 Z", fur)
        region("M24 68 H80 V91 H24 Z", light, 1.8f)
        if (playful) bookmark(68f, 65f)
        val bead = if (counted) 39f + 24f * beat(.15f, .7f) else 39f
        bar(24f, 74f, 80f, 74f, ink, 1.9f)
        bar(24f, 85f, 80f, 85f, ink, 1.9f)
        oval(29f, 74f, 4f, 5.6f, coral, 1.7f)
        oval(bead, 74f, 4.1f, 5.6f, gold, 1.7f)
        oval(75f, 74f, 4f, 5.6f, coral, 1.7f)
        oval(29f, 85f, 4f, 5.6f, teal, 1.7f)
        oval(65f, 85f, 4f, 5.6f, teal, 1.7f)
        oval(75f, 85f, 4f, 5.6f, gold, 1.7f)
        paw(true, 21f, 75f + motion * 2f)
        val point = when {
            // Lift off before returning to the rim. Leave the shifted gold bead visible.
            counted -> bead - 7f + 20f * beat(.81f, 1f)
            reading -> 74f - 12f * turn
            asking && (terse || shy) -> 74f - 14f * turn
            else -> 74f
        }
        val push = when {
            counted -> 9f * beat(0f, .16f) - 13f * beat(.7f, .89f)
            reading -> -4f * turn
            else -> 0f
        }
        paw(false, point, 63f + push - 2f * motion)
    }
}

/** A top-bound pocket notebook and fingertip distinguish the panda's count from a pen stroke. */
internal fun CastFrame.ledger() {
    val rise = if (shy && !asking) -9f else 0f
    val lean = if (flustered) 10f - 6f * turn else if (gentle) -4f else 0f
    joint(y = rise, angle = lean, px = 52f, py = 80f) {
        if (juggling) joint(-8f, -4f, -8f, 52f, 80f) { cover() }
        region("M32 61 H70 Q75 61 75 66 V92 Q75 97 70 97 H32 Q27 97 27 92 V66 Q27 61 32 61 Z", teal)
        region("M32 65 H70 V93 H32 Z", light, 1.5f)
        bar(35f, 72f, 67f, 72f, mint, 2f)
        for (x in 39..63 step 12) bar(x.toFloat(), 59f, x.toFloat(), 67f, ink, 3.2f)
        paw(true, 30f + 2f * motion, 79f - 2f * motion)
        if (counted && progress >= .41f) oval(55f, 82f, 4.1f, 4.1f, pine)
        if (reading) {
            paw(false, 78f, 68f + 13f * turn)
        } else {
            val tap = if (counted) beat(.06f, .41f) - beat(.47f, .88f) else 0f
            val point = if (asking) turn else 0f
            val x = 79f - 18f * tap - 5f * point
            val y = 68f + 10f * tap - motion * 3f + 9f * point
            paw(false, x, y)
            bar(x - 1f, y + 1f, x - 6f, y + 4f, ink, 7.6f)
            bar(x - 1f, y + 1f, x - 6f, y + 4f, pawColor, 4.1f)
        }
    }
}
