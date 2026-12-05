package com.dayforge.domain.model

import android.content.Intent

/** Presentation routing only. The completed session and its original authority are verified separately. */
enum class TimerStopOrigin {
    SCREEN, AUTOMATIC, EXTERNAL;

    fun attach(intent: Intent) { intent.putExtra(EXTRA, name) }

    companion object {
        private const val EXTRA = "com.dayforge.timer.stop_origin"
        fun read(intent: Intent?): TimerStopOrigin = entries.find { it.name == intent?.getStringExtra(EXTRA) } ?: EXTERNAL
    }
}
