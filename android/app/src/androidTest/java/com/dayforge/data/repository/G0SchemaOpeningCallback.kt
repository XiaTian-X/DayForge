package com.dayforge.data.repository

import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import com.dayforge.data.local.SyncSchemaCallback
import org.junit.Assert.assertEquals

/** G0 only: run every original initialization statement, with one optional onOpen transaction.
 * Does not supply a trusted schema, repair changed trigger bodies, or publish a certificate.
 * One instance belongs to one Room owner; any opening failure is terminal for that instance. */
internal class G0SchemaOpeningCallback(
    private val batched: Boolean,
    private val beforeSuccess: () -> Unit = {},
    private val afterEnd: () -> Unit = {}
) : RoomDatabase.Callback() {
    private var failure: Throwable? = null
    var bodies = 0
        private set
    override fun onCreate(db: SupportSQLiteDatabase) = SyncSchemaCallback.onCreate(db)
    override fun onOpen(db: SupportSQLiteDatabase) {
        failure?.let { throw it }
        try {
            timed("schema_callback_total") {
                // The facade never leaves this callback. No SQL text, bindings or data are logged.
                val observed = object : SupportSQLiteDatabase by db {
                    override fun execSQL(sql: String) = timed(
                        if (sql.trimStart().startsWith("CREATE TRIGGER")) "schema_callback_trigger" else "schema_callback_control"
                    ) { db.execSQL(sql) }
                }
                if (batched) timed("schema_callback_begin") { db.beginTransactionNonExclusive() }
                var bodyFailure: Throwable? = null
                try {
                    bodies++
                    timed("schema_callback_body") { SyncSchemaCallback.onOpen(observed) }
                    beforeSuccess()
                    if (batched) db.setTransactionSuccessful()
                } catch (error: Throwable) {
                    bodyFailure = error
                    throw error
                } finally {
                    if (batched) try { timed("schema_callback_end") { db.endTransaction() } }
                    catch (cleanup: Throwable) {
                        // Preserve the primary failure, but never treat a failed end as rollback proof.
                        if (bodyFailure != null) bodyFailure.addSuppressed(cleanup) else throw cleanup
                    }
                }
                afterEnd()
            }
        } catch (error: Throwable) { failure = error; throw error }
    }
    private fun <T> timed(name: String, body: () -> T): T {
        val trace=G0PhaseTrace.current.get()
        return if(trace==null) body() else trace.call(name,body)
    }
}

/** The independent reference describes all installed objects. An existing file still runs
 * the sync CREATE IF NOT EXISTS statements. The fence installer creates only missing guards.
 * The private journal separately watches every domain and production-witness table.
 */
internal fun G0PhaseTrace.assertExistingDomainOpen(reference: List<List<String?>>, compactJournal: Boolean = true) {
    fun names(type: String) = reference.filter { it[0] == "main" && it[1] == type }.map { requireNotNull(it[2]) }
    val tables = names("table") - setOf("android_metadata", "room_master_table", "sqlite_sequence")
    assertEquals(36, G0DomainSqlCatalog.columns.size)
    assertEquals(11, G0ProductionWitnessColumns.tableNames.size)
    assertEquals((G0DomainSqlCatalog.columns.keys + G0ProductionWitnessColumns.tableNames).sorted(), tables.sorted())

    fun triggers(prefix: String, targets: List<String>) = targets.flatMap { table ->
        listOf("insert", "update", "delete").map { action -> "${prefix}_${table}_$action" }
    }
    val sync = triggers("sync", listOf("habits", "completions", "metrics", "metric_logs", "habit_metric_links"))
    val fences = triggers("replica_fence", (tables - "next_replica_fence") + "control")
    assertEquals((sync + fences).sorted(), names("trigger").sorted())
    assertEquals(sync.size, count("schema_callback_trigger"))
    assertEquals(tables.size, count("journal_columns"))
    assertEquals(tables.size * 3, count("journal_trigger_ddl"))
    assertEquals(if (compactJournal) 1 else tables.size, count("journal_payload_ddl"))
}
