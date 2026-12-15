package com.dayforge.data.local

import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.repository.CountTrustSeal
import com.dayforge.data.repository.NextReplicaStorageProof
import com.dayforge.data.repository.projectCountFixtureToV19
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TimerMetricStopDirectUpgradeTest : CountCommandMigrationFixture() {
    private enum class Fault(val expectedFailure: String) {
        OLD_IDENTITY("TIMER_STOP_ROOM_IDENTITY"),
        NONEMPTY_STOP_TABLE("TIMER_STOP_MIGRATION_NOT_EMPTY")
    }

    @Test(timeout = 150_000) fun incompleteRoomIdentityRollsBackTheDirectUpgrade() = runBlocking<Unit> {
        verifyRollbackAndRetry(Fault.OLD_IDENTITY)
    }

    @Test(timeout = 150_000) fun nonemptyStopTableRollsBackTheDirectUpgrade() = runBlocking<Unit> {
        verifyRollbackAndRetry(Fault.NONEMPTY_STOP_TABLE)
    }

    private suspend fun verifyRollbackAndRetry(fault: Fault) {
        val access = access()
        lateinit var signed: CountTrustSeal.Header
        val before = source { sql -> signed = oldCountRoot(sql, access, dirty = false) }
        val config = SupportSQLiteOpenHelper.Configuration.builder(context).name("habit_database")
            .callback(object : SupportSQLiteOpenHelper.Callback(21) {
                override fun onCreate(db: SupportSQLiteDatabase) = error("Missing v19 file")
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                    check(oldVersion == 19 && newVersion == 21 && db.inTransaction())
                    CountCommandMigration.migrate(db)
                    TimerMetricStopMigration.migrate(db)
                    // These callbacks model two incomplete migration results. The guarded
                    // Framework transaction must reject each before advancing user_version.
                    if (fault == Fault.NONEMPTY_STOP_TABLE) {
                        db.execSQL("UPDATE room_master_table SET identity_hash=? WHERE id=42",
                            arrayOf(TimerMetricStopV21Schema.ROOM_V21))
                        db.execSQL("""INSERT INTO timer_metric_stops
                            (sessionUuid,stopSequence,stopCommandId,stoppedAt,habitUuid,accountId,
                             authenticationGeneration,origin,goalStage,metricStage)
                            VALUES ('fixture-session',1,'fixture-stop',0,'fixture-habit','fixture-account',
                             'fixture-generation','SCREEN','none','inactive')""")
                    }
                }
            }).build()
        val failure = CountTrustOpenHelperFactory(context).create(config).use { helper ->
            runCatching { helper.writableDatabase }.exceptionOrNull()
        }
        assertNotNull(failure)
        assertTrue(generateSequence(failure) { it.cause }.any { it.message == fault.expectedFailure })

        val unchanged = SupportSQLiteOpenHelper.Configuration.builder(context).name("habit_database")
            .callback(object : SupportSQLiteOpenHelper.Callback(19) {
                override fun onCreate(db: SupportSQLiteDatabase) = error("Missing original v19 file")
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = error("Unexpected upgrade")
            }).build()
        FrameworkSQLiteOpenHelperFactory().create(unchanged).use { helper ->
            val sql = helper.writableDatabase
            assertEquals(19, sql.version)
            assertTrue(before.contents == snapshot(sql).contents)
            assertEquals(signed, CountTrustSeal.read(sql))
        }

        val recovered = openCurrent()
        recovered.withTransaction {
            val sql = recovered.openHelper.writableDatabase
            assertEquals(CURRENT_HABIT_VERSION, sql.version)
            TimerMetricStopV21Schema.requireInitialState(sql, CURRENT_HABIT_VERSION)
            CountCommandStorageInitialization.verifyMandatory(sql)
            assertEquals(signed, CountTrustSeal.read(sql))
            val previous = requireNotNull(projectCountFixtureToV19(NextReplicaStorageProof(recovered).readInTransaction()))
            assertEquals(before.hash, previous.hash)
            assertTrue(before.contents == previous.contents)
        }
    }
}
