package com.dayforge.data.repository

import android.os.SystemClock
import androidx.sqlite.db.SupportSQLiteDatabase
import com.dayforge.data.local.CountCommandMigrationFixture
import com.dayforge.domain.model.isContractUuid
import kotlinx.serialization.json.*
import org.junit.Assert.*

/** Only armed around the original durable COUNT +1. Capture real committed main bytes before the
 * executing native END returns to the production caller. No callback runs in its next transaction. */
internal class CountSourceRegistrationWitness(private val connection: SupportSQLiteDatabase) {
    data class Committed(val commandId: String, val image: JsonObject, val endReturnedNs: Long)
    @Volatile private var thread: Thread? = null
    private var commandId: String? = null
    @Volatile private var committed: Committed? = null
    @Volatile private var faultNs = 0L

    fun inserted(sql: String, args: Array<out Any?>, db: SupportSQLiteDatabase) {
        // Keep all unrelated Room/invalidation transactions entirely outside the witness.
        if (db !== connection || sql != insertIntent) return
        synchronized(this) {
            check(commandId == null && db.inTransaction())
            val id = args.first() as String
            check(isContractUuid(id) && args[intentTable.columns.indexOf("action")] == CountCommandRecords.Action.COUNT_ADD.name)
            commandId = id
            thread = Thread.currentThread()
        }
    }

    fun ended(db: SupportSQLiteDatabase) {
        if (db !== connection || thread !== Thread.currentThread() || db.inTransaction()) return
        val endedAt = SystemClock.elapsedRealtimeNanos()
        val id = requireNotNull(commandId)
        thread = null
        // This is the native framework connection below the production and test wrappers. Its
        // read transaction cannot trigger this witness or the late rate/source fault.
        db.beginTransactionReadOnly()
        val captured = try {
            val image = CountCommandMigrationFixture.snapshot(db).contents
            val status = table(image, "count_command_status").single().jsonObject
            check(value(status, "commandId") == id && value(status, "execution") == "PREPARED" &&
                table(image, "count_command_results").isEmpty()) { "Original T0 END did not publish the prepared command" }
            db.setTransactionSuccessful()
            Committed(id, image, endedAt)
        } finally { db.endTransaction() }
        committed = captured
    }

    fun injected(db: SupportSQLiteDatabase) {
        val done = requireNotNull(committed)
        check(db === connection && db.inTransaction() && faultNs == 0L)
        faultNs = SystemClock.elapsedRealtimeNanos()
        check(faultNs > done.endReturnedNs)
    }

    fun faultTimeNs() = faultNs.also { check(it > 0L) }

    fun requireCommit(): Committed = requireNotNull(committed) { "No committed native COUNT registration witnessed" }

    companion object {
        private val intentTable = CountCommandRowPlan.Table.INTENT
        private val insertIntent = "INSERT INTO `${intentTable.sqlName}` (${intentTable.columns.joinToString(",") { "`$it`" }}) " +
            "VALUES(${intentTable.columns.joinToString(",") { "?" }})"
        private fun table(image: JsonObject, name: String) = image.getValue("tables").jsonObject.getValue(name).jsonArray
        private fun value(row: JsonObject, column: String) = row.getValue(column).jsonObject.getValue("value").jsonPrimitive.content

        /** Domain tables, SQL schema, existing command nodes, control row, original command identity
         * and initial frontier all have independent oracles. The T1 comparison later is unconditional
         * over the *entire* image, including every catalog/node/control byte. */
        fun checkFresh(before: JsonObject, registered: Committed) {
            val after = registered.image
            val bt = before.getValue("tables").jsonObject
            val at = after.getValue("tables").jsonObject
            assertEquals(before - "tables", after - "tables")
            assertEquals(bt.keys, at.keys)
            val changed = setOf("count_command_intents", "count_command_status", "count_command_nodes",
                "count_command_recovery_roots", "count_trust_control")
            for (name in bt.keys - changed) assertTrue("Unexpected T0 change in $name", bt[name] == at[name])
            for (name in listOf("count_command_intents", "count_command_status")) {
                assertTrue(table(before, name).isEmpty())
                assertEquals(registered.commandId, value(table(after, name).single().jsonObject, "commandId"))
            }
            assertTrue(table(after, "count_command_results").isEmpty())
            val oldNodes = table(before, "count_command_nodes")
            val nodes = table(after, "count_command_nodes")
            assertTrue(nodes.size > oldNodes.size && nodes.containsAll(oldNodes))
            val oldControl = table(before, "count_trust_control").single().jsonObject
            val control = table(after, "count_trust_control").single().jsonObject
            assertEquals(oldControl - "commandRootHash", control - "commandRootHash")
            assertNotEquals(oldControl["commandRootHash"], control["commandRootHash"])
            val oldRoot = table(before, "count_command_recovery_roots").single().jsonObject
            val root = table(after, "count_command_recovery_roots").single().jsonObject
            for (column in listOf("id", "storageId", "datasetId", "initializationSource"))
                assertEquals(oldRoot[column], root[column])
            assertEquals("0", value(oldRoot, "pendingCount"))
            assertEquals("1", value(root, "pendingCount"))
            assertEquals(registered.commandId, value(root, "pendingHeadId"))
            assertEquals(registered.commandId, value(root, "pendingTailId"))
        }
    }
}
