package com.dayforge.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import com.dayforge.data.local.entity.TimerMetricStopEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface TimerMetricStopDao {
    @Insert suspend fun insert(row: TimerMetricStopEntity)

    @Query("SELECT * FROM timer_metric_stops WHERE sessionUuid=:uuid")
    suspend fun get(uuid: String): TimerMetricStopEntity?

    @Query("SELECT * FROM timer_metric_stops WHERE (habitUuid=:habit OR :habit IS NULL) AND " +
        "(metricStage IN ('pending','saved') OR goalStage='pending') ORDER BY stoppedAt,sessionUuid")
    suspend fun outstanding(habit: String?): List<TimerMetricStopEntity>

    @Query("SELECT DISTINCT habitUuid FROM timer_metric_stops WHERE metricStage IN ('pending','saved') OR goalStage='pending'")
    fun observeOutstandingHabits(): Flow<List<String>>

    @Query("UPDATE timer_metric_stops SET metricStage='saved',submission=:submission WHERE sessionUuid=:uuid " +
        "AND metricStage IN ('pending','inactive') AND submission IS NULL")
    suspend fun save(uuid: String, submission: String): Int

    @Query("UPDATE timer_metric_stops SET metricStage='delivered' WHERE sessionUuid=:uuid AND metricStage='saved'")
    suspend fun deliver(uuid: String): Int

    @Query("UPDATE timer_metric_stops SET metricStage='skipped' WHERE sessionUuid=:uuid AND metricStage IN ('pending','inactive')")
    suspend fun skip(uuid: String): Int

    @Query("UPDATE timer_metric_stops SET goalStage='resolved', metricStage=CASE WHEN metricStage='inactive' AND :hasLinks THEN 'pending' ELSE metricStage END WHERE sessionUuid=:uuid AND goalStage='pending'")
    suspend fun resolveGoal(uuid: String, hasLinks: Boolean): Int
}
