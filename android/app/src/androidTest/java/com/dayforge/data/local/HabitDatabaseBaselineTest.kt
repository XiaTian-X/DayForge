package com.dayforge.data.local

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.model.HabitSchedule
import com.dayforge.data.model.HabitType
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4

@RunWith(AndroidJUnit4::class)
class HabitDatabaseBaselineTest {
    @get:org.junit.Rule val storage = com.dayforge.data.local.PhysicalDatabaseRule()

    private lateinit var context: Context
    private lateinit var database: HabitDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = storage.database
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun providerReusesTheProcessDatabaseInstance() {
        assertSame(database, HabitDatabaseProvider.getInstance(context))
    }

    @Test
    fun freshDatabaseMatchesCurrentSchema() {
        val sqlite = database.openHelper.writableDatabase
        val tables = sqlite.query(
            "SELECT name FROM sqlite_master WHERE type = 'table'"
        ).use { cursor ->
            buildSet {
                while (cursor.moveToNext()) add(cursor.getString(0))
            }
        }
        val expectedTables = setOf(
            "habits",
            "completions",
            "count_days",
            "timelogs",
            "metrics",
            "metric_logs",
            "habit_metric_links",
            "sync_outbox",
            "sync_entity_state",
            "sync_conflicts",
            "sync_control",
            "timer_command_outbox",
            "timer_segments",
            "timelog_day_allocations",
            "local_fact_submissions",
            "completion_metric_prompts",
            "one_time_transmissions",
            "next_recovery_state",
            "next_request_origins",
            "next_transmissions",
            "next_acceptances",
            "next_structural_dependencies",
            "next_structural_supersessions",
            "next_sync_state",
            "next_rejections",
            "next_challenge_state",
            "next_challenge_rounds",
            "next_challenge_births",
            "next_restart_materializations",
            "next_restart_plan_proofs",
            "next_config_imports",
            "next_config_import_payloads",
            "next_recovery_audits",
            "next_abandoned_requests",
            "next_recovery_audit_payloads",
            "timer_metric_stops"
        )

        assertCurrentHabitSchema(sqlite)
        assertTrue(tables.containsAll(expectedTables))
        sqlite.query("SELECT identity_hash FROM room_master_table WHERE id=42").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(currentHabitIdentity(), cursor.getString(0))
        }
        sqlite.query("SELECT suppressOutbox FROM sync_control WHERE id = 1").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(0, cursor.getInt(0))
        }
    }

    @Test
    fun freshDatabaseInstallsSyncTriggers() = runBlocking {
        val habit = HabitEntity(
            name = "Baseline habit",
            description = "",
            habitType = HabitType.CHECK_IN,
            iconResId = 0,
            colorHex = "#2196F3",
            schedule = HabitSchedule.Daily,
            targetValue = 1
        )
        val id = database.habitDao().insert(habit)
        val stored = habit.copy(id = id)
        database.habitDao().update(stored.copy(name = "Updated baseline habit"))
        database.habitDao().delete(stored.copy(name = "Updated baseline habit"))

        val sqlite = database.openHelper.writableDatabase
        val triggers = sqlite.query(
            "SELECT name FROM sqlite_master WHERE type = 'trigger' AND name LIKE 'sync_%'"
        ).use { cursor ->
            buildSet {
                while (cursor.moveToNext()) add(cursor.getString(0))
            }
        }
        val expectedTriggers = listOf(
            "habits",
            "completions",
            "metrics",
            "metric_logs",
            "habit_metric_links"
        ).flatMap { table ->
            listOf("insert", "update", "delete").map { action -> "sync_${table}_$action" }
        }.toSet()
        assertEquals(expectedTriggers, triggers)

        sqlite.query(
            "SELECT action FROM sync_outbox WHERE recordType = 'habit' ORDER BY id"
        ).use { cursor ->
            val actions = buildList {
                while (cursor.moveToNext()) add(cursor.getString(0))
            }
            assertEquals(listOf("upsert", "upsert", "delete"), actions)
        }
    }

}
