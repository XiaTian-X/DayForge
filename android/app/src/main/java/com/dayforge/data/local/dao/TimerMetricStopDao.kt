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

    // Only changes in outstanding stop state, visible source or eligibility invalidate the menu.
    @Query("SELECT s.sessionUuid, s.goalStage, s.metricStage, habits.name AS habitName, habits.habitType, " +
        "EXISTS (SELECT 1 FROM habit_metric_links links JOIN metrics ON metrics.id=links.metricId " +
        "WHERE links.habitId=habits.id AND links.isActive=1 AND links.promptOnComplete=1 AND" +
        VISIBLE_LINK_SQL + ") AS promptEligible FROM timer_metric_stops s JOIN habits ON habits.uuid=s.habitUuid " +
        "WHERE (s.goalStage='pending' OR s.metricStage IN ('pending','saved')) AND" + VISIBLE_HABIT +
        "ORDER BY s.sessionUuid")
    fun observeCatalog(): Flow<List<StopCatalogChange>>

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

data class StopCatalogChange(val sessionUuid: String, val goalStage: String, val metricStage: String,
    val habitName: String, val habitType: String, val promptEligible: Boolean)
