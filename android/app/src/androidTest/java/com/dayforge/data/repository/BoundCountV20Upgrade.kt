package com.dayforge.data.repository

import com.dayforge.data.local.CURRENT_HABIT_VERSION

import android.content.Context
import android.os.Bundle
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.data.local.CountCommandMigrationFixture
import com.dayforge.data.local.CountCommandStorageInitialization
import com.dayforge.data.local.HabitDatabase
import com.dayforge.data.local.TimerMetricStopV21Schema

/** Only the separate two-APK host run requests this comparison. Ordinary COUNT process
 * recovery retains its original seven assertions and still uses its current-version file. */
internal object BoundCountV20Upgrade {
    fun original(context: Context, protocol: CountCommandProcessProtocol): ReplicaStorageProof? {
        val marker = InstrumentationRegistry.getArguments().getString("df_bound_upgrade") ?: return null
        check(marker == "20_to_21" && protocol.phase == CountCommandProcessProtocol.Phase.RECOVER &&
            protocol.case == CountCommandProcessProtocol.Case.POST_T1_END)
        check(context.packageName == "com.dayforge.testbed" && context.getDatabasePath("habit_database").isFile)
        val ref = CountCommandReference.decode(protocol.priorCheckpoint().getValue("reference").toString())
        val callback = object : SupportSQLiteOpenHelper.Callback(20) {
            override fun onConfigure(db: SupportSQLiteDatabase) = check(db.version == 20)
            override fun onCreate(db: SupportSQLiteDatabase) = error("Original v20 file required")
            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = error("Expected original v20")
        }
        val config = SupportSQLiteOpenHelper.Configuration.builder(context).name("habit_database").callback(callback).build()
        return FrameworkSQLiteOpenHelperFactory().create(config).use { helper ->
            val sql = helper.writableDatabase
            sql.beginTransactionReadOnly()
            try {
                TimerMetricStopV21Schema.requireIdentity(sql, 20)
                val signed = CountCommandStorageInitialization.verifyRootAnchor(sql).header
                check(signed.mode == CountCommandRootCodec.Mode.ACCOUNT_BOUND && signed.datasetId == ref.datasetId)
                check(signed.namespace?.hash == ref.namespaceHash && signed.pending.count == 1L &&
                    signed.pending.head == ref.commandId && signed.pending.tail == ref.commandId)
                sql.query("SELECT inputHash,execution,delivery FROM count_command_status WHERE commandId=?",
                    arrayOf(ref.commandId)).use { cursor ->
                    check(cursor.moveToFirst() && cursor.getString(0) == ref.inputHash &&
                        cursor.getString(1) == "APPLIED" && cursor.getString(2) == "FOLLOW_UP_PENDING" && !cursor.moveToNext())
                }
                CountCommandMigrationFixture.snapshot(sql).also { sql.setTransactionSuccessful() }
            } finally { sql.endTransaction() }
        }
    }

    suspend fun verify(database: HabitDatabase, old: ReplicaStorageProof) = database.withTransaction {
        val sql = database.openHelper.writableDatabase
        check(sql.version == CURRENT_HABIT_VERSION)
        TimerMetricStopV21Schema.requireInitialState(sql, CURRENT_HABIT_VERSION)
        check(CountCommandStorageInitialization.verifyRootAnchor(sql).header.mode == CountCommandRootCodec.Mode.ACCOUNT_BOUND)
        val retained = requireNotNull(projectCountFixtureToV20(NextReplicaStorageProof(database).readInTransaction()))
        check(retained.hash == old.hash && retained.contents == old.contents)
        InstrumentationRegistry.getInstrumentation().sendStatus(1, Bundle().apply {
            putString("df_bound_upgrade_source_hash", old.hash)
            putString("df_bound_upgrade_retained_hash", retained.hash)
        })
    }
}
