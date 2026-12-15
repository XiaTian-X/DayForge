package com.dayforge.data.local

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/** v20 metric observations have no STOP foreign identity. Only new stops create receipts. */
object TimerMetricStopMigration : Migration(20, 21) {
    internal const val TABLE = "timer_metric_stops"
    internal const val CREATE = "CREATE TABLE `timer_metric_stops` (`sessionUuid` TEXT NOT NULL, `stopSequence` INTEGER NOT NULL, " +
        "`stopCommandId` TEXT NOT NULL, `stoppedAt` INTEGER NOT NULL, `habitUuid` TEXT NOT NULL, `accountId` TEXT NOT NULL, " +
        "`authenticationGeneration` TEXT NOT NULL, `serverInstanceId` TEXT, `syncEpoch` TEXT, `deviceId` TEXT, `storageId` TEXT, " +
        "`typedClaim` TEXT, `legacyClaim` TEXT, `origin` TEXT NOT NULL, `goalStage` TEXT NOT NULL, `goalClaim` TEXT, " +
        "`metricStage` TEXT NOT NULL, `submission` TEXT, PRIMARY KEY(`sessionUuid`))"
    internal const val INDEX = "CREATE INDEX `index_timer_metric_stops_habitUuid` ON `timer_metric_stops` (`habitUuid`)"
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(CREATE)
        db.execSQL(INDEX)
        TimerMetricStopV21Schema.guards.values.forEach(db::execSQL)
    }
}
