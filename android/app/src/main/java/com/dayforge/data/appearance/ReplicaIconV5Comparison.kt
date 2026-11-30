package com.dayforge.data.appearance

import android.database.Cursor
import com.dayforge.data.local.ReplicaArchiveLimits
import com.dayforge.data.repository.syncPayloadHash
import kotlinx.serialization.json.*

/** Comparison only, after the normal full Room/schema, native types and file/metadata checks.
 * The saved digest still has to match every retained sqlite_master row, rootpage and data cell.
 */
internal object ReplicaIconV5Comparison {
    private const val TABLE = "icon_pack_preferences"
    private const val INDEX = "sqlite_autoindex_icon_pack_preferences_1"
    private const val V5_IDENTITY = "2d2d7168e78f5924a1c0800a8e3159f9"
    private const val V6_IDENTITY = "eb2c13e7021b116f1fd90d352859d4e9"

    fun previousHash(proof: IconRecoveryDatabaseProof): String? {
        val contents = proof.contents
        if (contents.getValue("user_version") != JsonPrimitive(6)) return null
        val tables = contents.getValue("tables").jsonObject
        if (proof.metadata.preference != null || tables.getValue(TABLE).jsonArray.isNotEmpty()) return null
        val identity = contents.getValue("room_identity").jsonObject
        val added = frameworkRows(contents)
        val retained = contents.getValue("schema").jsonArray - added.toSet()
        val previous = JsonObject(contents + mapOf(
            "user_version" to JsonPrimitive(5),
            "room_identity" to JsonObject(identity + ("identity_hash" to cell(Cursor.FIELD_TYPE_STRING, JsonPrimitive(V5_IDENTITY)))),
            "schema" to JsonArray(retained),
            "tables" to JsonObject(tables - TABLE)
        ))
        return syncPayloadHash(previous.toString())
    }

    /** Only the canonical encoding of the two new schema rows and an EMPTY table costs
     * zero logical bytes. Any preference row, extra field elsewhere, or noncanonical JSON
     * whitespace consumes the original 32 MiB. No v5 projection is stored or authorized here.
     */
    fun requireWithinBudget(contents: JsonObject, byteLength: Long) {
        require(byteLength in 0..ReplicaArchiveLimits.RAW_ICON_BYTES) { "ICON_RECOVERY_PREVIEW_TOO_LARGE" }
        if (byteLength <= ReplicaArchiveLimits.BUSINESS_BYTES) return
        require(contents["user_version"] == JsonPrimitive(6)) { "ICON_RECOVERY_PREVIEW_TOO_LARGE" }
        val tables = contents.getValue("tables").jsonObject
        require(tables.size > 1 && tables.getValue(TABLE) is JsonArray) { "ICON_RECOVERY_SCHEMA_INVALID" }
        val added = frameworkRows(contents)
        val schemaOverhead = added.sumOf { it.toString().length + 1 } // fixed ASCII rows and their commas
        val tableOverhead = "\"$TABLE\":[],".length
        require(byteLength - schemaOverhead - tableOverhead <= ReplicaArchiveLimits.BUSINESS_BYTES) {
            "ICON_RECOVERY_PREVIEW_TOO_LARGE"
        }
    }

    private fun frameworkRows(contents: JsonObject): List<JsonObject> {
        val identity = contents.getValue("room_identity").jsonObject
        require(identity == buildJsonObject {
            put("id", cell(Cursor.FIELD_TYPE_INTEGER, JsonPrimitive(42)))
            put("identity_hash", cell(Cursor.FIELD_TYPE_STRING, JsonPrimitive(V6_IDENTITY)))
        }) { "ICON_RECOVERY_SCHEMA_INVALID" }
        val schema = contents.getValue("schema").jsonArray.map { it.jsonObject }
        val added = schema.filter { it.getValue("tbl_name") == cell(Cursor.FIELD_TYPE_STRING, JsonPrimitive(TABLE)) }
        require(schema.size > 2 && added.size == 2) { "ICON_RECOVERY_SCHEMA_INVALID" }
        val names = mutableSetOf<String>()
        for (row in added) {
            val name = row.getValue("name").jsonObject.getValue("value").jsonPrimitive.content
            val root = row.getValue("rootpage").jsonObject.getValue("value").jsonPrimitive.long
            require(names.add(name) && name in setOf(TABLE, INDEX) && root in 2L..4_294_967_294L &&
                schema.count { it.getValue("rootpage") == row.getValue("rootpage") } == 1 &&
                row == buildJsonObject {
                    put("type", cell(Cursor.FIELD_TYPE_STRING, JsonPrimitive(if (name == TABLE) "table" else "index")))
                    put("name", cell(Cursor.FIELD_TYPE_STRING, JsonPrimitive(name)))
                    put("tbl_name", cell(Cursor.FIELD_TYPE_STRING, JsonPrimitive(TABLE)))
                    put("rootpage", cell(Cursor.FIELD_TYPE_INTEGER, JsonPrimitive(root)))
                    put("sql", if (name == TABLE) cell(Cursor.FIELD_TYPE_STRING, JsonPrimitive(AccountIconDatabase.PREFERENCE_TABLE_SQL))
                        else cell(Cursor.FIELD_TYPE_NULL, JsonNull))
                }) { "ICON_RECOVERY_SCHEMA_INVALID" }
        }
        return added
    }

    private fun cell(type: Int, value: JsonElement) = buildJsonObject {
        put("sqlite_type", type); put("value", value)
    }
}
