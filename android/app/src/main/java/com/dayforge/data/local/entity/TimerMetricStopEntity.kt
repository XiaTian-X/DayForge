package com.dayforge.data.local.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** Local follow-up for exactly one terminal STOP. No sync identity or cascading deletion. */
@Entity(tableName = "timer_metric_stops", indices = [Index("habitUuid")])
data class TimerMetricStopEntity(
    @PrimaryKey val sessionUuid: String,
    val stopSequence: Int,
    val stopCommandId: String,
    val stoppedAt: Long,
    val habitUuid: String,
    val accountId: String,
    val authenticationGeneration: String,
    val serverInstanceId: String?,
    val syncEpoch: String?,
    val deviceId: String?,
    val storageId: String?,
    val typedClaim: String?,
    val legacyClaim: String?,
    val origin: String,
    val goalStage: String,
    val goalClaim: String?,
    val metricStage: String,
    val submission: String?
)
