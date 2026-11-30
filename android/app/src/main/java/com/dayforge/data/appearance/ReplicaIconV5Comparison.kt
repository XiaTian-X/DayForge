package com.dayforge.data.appearance

import android.database.Cursor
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
        require(identity.getValue("id") == cell(Cursor.FIELD_TYPE_INTEGER, JsonPrimitive(42)) &&
            identity.getValue("identity_hash") == cell(Cursor.FIELD_TYPE_STRING, JsonPrimitive(V6_IDENTITY))) {
            "ICON_RECOVERY_SCHEMA_INVALID"
        }
        val added = mutableSetOf<String>()
        val retained = contents.getValue("schema").jsonArray.filter { element ->
            val row = element.jsonObject
            if (row.getValue("tbl_name") != cell(Cursor.FIELD_TYPE_STRING, JsonPrimitive(TABLE))) return@filter true
            val name = row.getValue("name").jsonObject.getValue("value").jsonPrimitive.content
            require(added.add(name) && when (name) {
                TABLE -> row.getValue("type") == cell(Cursor.FIELD_TYPE_STRING, JsonPrimitive("table")) &&
                    row.getValue("sql") == cell(Cursor.FIELD_TYPE_STRING, JsonPrimitive(AccountIconDatabase.PREFERENCE_TABLE_SQL))
                INDEX -> row.getValue("type") == cell(Cursor.FIELD_TYPE_STRING, JsonPrimitive("index")) &&
                    row.getValue("sql") == cell(Cursor.FIELD_TYPE_NULL, JsonNull)
                else -> false
            }) { "ICON_RECOVERY_SCHEMA_INVALID" }
            false
        }
        require(added == setOf(TABLE, INDEX)) { "ICON_RECOVERY_SCHEMA_INVALID" }
        val previous = JsonObject(contents + mapOf(
            "user_version" to JsonPrimitive(5),
            "room_identity" to JsonObject(identity + ("identity_hash" to cell(Cursor.FIELD_TYPE_STRING, JsonPrimitive(V5_IDENTITY)))),
            "schema" to JsonArray(retained),
            "tables" to JsonObject(tables - TABLE)
        ))
        return syncPayloadHash(previous.toString())
    }

    private fun cell(type: Int, value: JsonElement) = buildJsonObject {
        put("sqlite_type", type); put("value", value)
    }
}
