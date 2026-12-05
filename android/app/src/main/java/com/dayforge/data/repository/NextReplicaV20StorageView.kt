package com.dayforge.data.repository

import android.database.Cursor
import com.dayforge.data.local.ReplicaSchemaSql
import com.dayforge.data.local.ReplicaSqlSchema
import com.dayforge.data.local.TimerMetricStopMigration
import com.dayforge.data.local.TimerMetricStopV21Schema
import kotlinx.serialization.json.*
import java.util.Locale

/** The empty additive STOP table can be compared to a frozen v20 archive. Rows are never imported as authority. */
internal object NextReplicaV20StorageView {
    const val ROOM_IDENTITY = TimerMetricStopV21Schema.ROOM_V21
    fun project(proof: ReplicaStorageProof): ReplicaStorageProof? {
        if (proof.contents.getValue("user_version") != JsonPrimitive(21)) return null
        if (proof.contents.getValue("tables").jsonObject.getValue(TimerMetricStopMigration.TABLE).jsonArray.isNotEmpty()) return null
        val previous = forAccounting(proof.contents)
        return ReplicaStorageProof(previous, syncPayloadHash(previous.toString()))
    }

    private fun cell(type: Int, value: JsonElement) = buildJsonObject {
        put("sqlite_type", type); put("value", value)
    }
    private fun text(row: JsonObject, key: String): String {
        val value = row.getValue(key).jsonObject.getValue("value").jsonPrimitive
        require(value.isString && row[key] == cell(Cursor.FIELD_TYPE_STRING, value))
        return value.content
    }
    private fun number(row: JsonObject, key: String): Long {
        val value = row.getValue(key).jsonObject.getValue("value").jsonPrimitive
        require(!value.isString && row[key] == cell(Cursor.FIELD_TYPE_INTEGER, value))
        return value.long
    }

    /** Accounting callers add every removed user row back into the bounded data image. */
    fun forAccounting(contents: JsonObject): JsonObject {
        require(contents.getValue("user_version") == JsonPrimitive(21))
        val tables = contents.getValue("tables").jsonObject
        val schema = contents.getValue("schema").jsonArray
        val names = TimerMetricStopV21Schema.names
        val rows = schema.map { element ->
            val row = element.jsonObject
            // Both the retained v20 rows and the six v21 additions share the original proof row format.
            NextReplicaV19StorageView.requireSchemaColumns(row)
            val type = text(row,"type")
            val name = text(row,"name")
            val page = number(row,"rootpage")
            require(page >= 0 && (name !in names || if (type == "trigger") page == 0L else page > 0L))
            listOf(type, name, text(row,"tbl_name"),
                if (row["sql"] == cell(Cursor.FIELD_TYPE_NULL, JsonNull)) null else text(row,"sql"))
        }
        TimerMetricStopV21Schema.previousSchema(rows)
        val master = tables.getValue("room_master_table").jsonArray.single().jsonObject
        require(master.keys == setOf("__recovery_rowid","id","identity_hash") && number(master,"__recovery_rowid") == 42L &&
            number(master,"id") == 42L && text(master,"identity_hash") == ROOM_IDENTITY)
        val oldMaster = JsonObject(master + ("identity_hash" to
            cell(Cursor.FIELD_TYPE_STRING, JsonPrimitive(NextReplicaV19StorageView.CURRENT_ROOM_IDENTITY))))
        require(TimerMetricStopMigration.TABLE in tables)
        return JsonObject(contents + mapOf("user_version" to JsonPrimitive(20),
            "schema" to JsonArray(schema.filter { text(it.jsonObject, "name") !in names }),
            "tables" to JsonObject((tables - TimerMetricStopMigration.TABLE) + ("room_master_table" to JsonArray(listOf(oldMaster))))))
    }

    fun parsedPrevious(raw: ReplicaStorageProof, fresh: Map<String, ReplicaSqlSchema.SchemaObject>): Map<String, ReplicaSqlSchema.SchemaObject>? {
        val removed = mutableSetOf<String>()
        for (element in raw.contents.getValue("schema").jsonArray) {
            val row = element.jsonObject
            val name = text(row, "name")
            if (name !in TimerMetricStopV21Schema.names) continue
            val type = text(row, "type")
            val key = "$type.${name.lowercase(Locale.ROOT)}"
            val actual = fresh[key] ?: return null
            val owner = TimerMetricStopMigration.TABLE
            if (actual.owner != owner || actual.type != type) return null
            val definition = when (type) {
                "table" -> ReplicaSchemaSql.table(ReplicaSchemaSql.tokens(text(row,"sql")), owner)
                "trigger" -> listOf(ReplicaSchemaSql.tokens(text(row,"sql")))
                "index" -> {
                    val primary = name == "sqlite_autoindex_timer_metric_stops_1"
                    listOf(listOf(actual.name, if (primary) "1" else "0", if (primary) "pk" else "c", "0"),
                        listOf("0","column",if (primary) "sessionuuid" else "habituuid","0","binary","1"),
                        listOf("1","rowid","","0","binary","0"))
                }
                else -> return null
            }
            if (definition != actual.definition || !removed.add(key)) return null
        }
        return fresh.filterKeys { it !in removed }.takeIf { removed.size == TimerMetricStopV21Schema.names.size }
    }
}
