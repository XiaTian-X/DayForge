package com.dayforge.data.repository

import android.database.Cursor
import com.dayforge.data.api.decodeFrozenSyncRequest
import com.dayforge.data.api.dto.*
import com.dayforge.data.local.HabitDatabase
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*

/** A remaining local transmission or receipt cannot become a peer-only timer by losing its origin. */
internal suspend fun requireTimerOrigins(database: HabitDatabase, habit: String, selected: String?, sessions: Set<String>) {
    check(database.inTransaction())
    val dao = database.nextRequestDao()
    fun relevant(session: String?, activity: String?) = if (selected != null) session == selected
        else activity == habit || session in sessions
    for (table in listOf("next_transmissions", "next_acceptances")) {
        var after: Long? = null
        while (true) {
            currentCoroutineContext().ensureActive()
            val cursor = after
            val continuation = if (cursor == null) "" else "AND t.rowid > ?"
            val args: Array<Any> = if (cursor == null) arrayOf(NEXT_TIMER) else arrayOf(NEXT_TIMER, cursor)
            val rows = database.openHelper.writableDatabase.query(
                "SELECT t.rowid,t.requestId FROM main.$table t WHERE t.kind=? $continuation " +
                    "AND NOT EXISTS (SELECT 1 FROM main.next_request_origins o WHERE o.kind=t.kind AND o.requestId=t.requestId) " +
                    "ORDER BY t.rowid LIMIT 128", args).use { c ->
                buildList { while (c.moveToNext()) {
                    check(c.getType(0) == Cursor.FIELD_TYPE_INTEGER && c.getType(1) == Cursor.FIELD_TYPE_STRING)
                    add(c.getLong(0) to c.getString(1))
                } }
            }
            for ((_, id) in rows) {
                currentCoroutineContext().ensureActive()
                val related = if (table == "next_transmissions") {
                    val data = requireNotNull(dao.transmission(NEXT_TIMER, id)).wireBytes
                    val objectKeys = Json.parseToJsonElement(data.decodeToString(throwOnInvalidSequence = true)).jsonObject.keys
                    if ("challenge_contract" in objectKeys || "contexts" in objectKeys) {
                        val batch = decodeFrozenSyncRequest(data, RoundTimerCommandBatchRequest.serializer())
                        batch.commands.any { relevant(it.sessionId, it.activityUuid ?: batch.contextFor(it.commandId).head?.activityUuid) }
                    } else decodeFrozenSyncRequest(data, TimerCommandBatchRequest.serializer()).commands.any { relevant(it.sessionId, it.activityUuid) }
                } else {
                    val body = requireNotNull(dao.acceptance(NEXT_TIMER, id)).resultJson
                    val reply = decodeFrozenSyncRequest(body.toByteArray(Charsets.UTF_8), TimerCommandResult.serializer())
                    relevant(reply.sessionId, reply.session?.activityUuid) || relevant(reply.session?.sessionId, reply.session?.activityUuid)
                }
                check(!related) { "TIMER_REMOTE_ORIGINAL_SOURCE_MISSING" }
            }
            if (rows.size < 128) break
            after = rows.last().first
        }
    }
}
