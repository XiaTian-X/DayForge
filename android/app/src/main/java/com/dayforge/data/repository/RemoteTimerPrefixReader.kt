package com.dayforge.data.repository

import android.database.Cursor
import com.dayforge.data.api.decodeFrozenSyncRequest
import com.dayforge.data.api.dto.*
import com.dayforge.data.local.HabitDatabase
import com.dayforge.data.local.LocalSyncAccess
import com.dayforge.data.local.entity.TimeLogEntity
import com.dayforge.data.local.entity.TimerSegmentEntity
import com.dayforge.domain.model.isContractUuid
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** All evidence is read from the caller's current Room snapshot, including reverse membership. */
internal class RemoteTimerPrefixReader(private val db: HabitDatabase) {
    private val sql get() = db.openHelper.writableDatabase
    private val requests get() = db.nextRequestDao()

    fun auditLocalRows(session: String) {
        check(db.inTransaction())
        val nullable = setOf("endTime", "pausedAt", "timerLastCommandAt", "timerElapsedRealtimeAnchor", "timerBootCount", "endedAt")
        val ints = setOf("durationSeconds", "timerNextCommandSequence", "timerControlGeneration", "timerBootCount", "sequence")
        for ((table, key) in listOf("timelogs" to "uuid", "timer_segments" to "sessionUuid", "timelog_day_allocations" to "sessionUuid")) {
            sql.query("SELECT * FROM main.`$table` WHERE `$key`=?", arrayOf(session)).use { row ->
                while (row.moveToNext()) for (i in 0 until row.columnCount) {
                    val name = row.getColumnName(i)
                    if (name in nullable && row.isNull(i)) continue
                    val type = if (name in setOf("uuid", "timerTimezone", "sessionUuid", "localDate", "timezone")) Cursor.FIELD_TYPE_STRING else Cursor.FIELD_TYPE_INTEGER
                    require(row.getType(i) == type) { "TIMER_TERMINAL_STORAGE_TYPE_CHANGED" }
                    if (name in ints) require(row.getLong(i) in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong())
                    if (name == "isPaused") require(row.getLong(i) in 0..1)
                }
            }
        }
    }

    /** Find the union from independently stored source, sent bytes and both kinds of replies.
     * Any escaped JSON must also be inspected: an escaped session UUID need not contain its literal spelling.
     * A valid candidate for a different session does not become a dependency.
     */
    private suspend fun members(table: String, field: String, session: String): Set<String> {
        val result = linkedSetOf<String>()
        val text = "CAST(`$field` AS TEXT)"
        var lastRow: Long? = null
        while (true) {
            val prior = lastRow
            val where = if (prior == null) "" else "rowid>? AND "
            val args: Array<Any> = if (prior == null) arrayOf<Any>(NEXT_TIMER, session) else arrayOf<Any>(prior, NEXT_TIMER, session)
            val keys = sql.query("SELECT rowid,requestId FROM main.`$table` WHERE ${where}kind=? AND " +
                "(instr($text,?)>0 OR instr($text,char(92))>0) ORDER BY rowid LIMIT 128", args).use { c ->
                buildList {
                    while (c.moveToNext()) {
                        require(c.getType(0) == Cursor.FIELD_TYPE_INTEGER && c.getType(1) == Cursor.FIELD_TYPE_STRING)
                        add(c.getLong(0) to c.getString(1))
                    }
                }
            }
            for ((_, id) in keys) {
                currentCoroutineContext().ensureActive()
                require(isContractUuid(id))
                requireNotNull(NextRequestSql.rowHash(db, table, "kind=? AND requestId=?", arrayOf(NEXT_TIMER, id)))
                val belongs = when (table) {
                    "next_request_origins" -> decodeNextTimerIntent(requireNotNull(requests.origin(NEXT_TIMER, id)).intentJson).command.sessionId == session
                    "next_transmissions" -> {
                        val wire = requireNotNull(requests.transmission(NEXT_TIMER, id)).wireBytes
                        decodeFrozenSyncRequest(wire, RoundTimerCommandBatchRequest.serializer()).commands.any { it.sessionId == session }
                    }
                    else -> {
                        val body = if (table == "next_acceptances") requireNotNull(requests.acceptance(NEXT_TIMER, id)).resultJson
                            else requireNotNull(db.nextSyncStateDao().rejection(NEXT_TIMER, id)).resultJson
                        val reply = decodeFrozenSyncRequest(body.toByteArray(Charsets.UTF_8), TimerCommandResult.serializer())
                        reply.sessionId == session || reply.session?.sessionId == session
                    }
                }
                if (belongs) check(result.add(id))
            }
            if (keys.size < 128) break
            lastRow = keys.last().first
        }
        return result
    }

    suspend fun hasOriginalStart(session: String): Boolean =
        members("next_request_origins", "intentJson", session).any { request ->
            decodeNextTimerIntent(requireNotNull(requests.origin(NEXT_TIMER, request)).intentJson).command.commandType == "start"
        }

    suspend fun read(access: LocalSyncAccess, active: TimeLogEntity, segments: List<TimerSegmentEntity>): RemoteTimerPrefix {
        check(db.inTransaction())
        val account = access.session.authentication.userId
        val device = requireNotNull(access.deviceId)
        val session = active.uuid
        require("sync.read" in access.capabilities && isContractUuid(session))
        val ids = members("next_request_origins", "intentJson", session)
        require(ids.isNotEmpty() && ids == members("next_transmissions", "wireBytes", session) &&
            ids == members("next_acceptances", "resultJson", session) && members("next_rejections", "resultJson", session).isEmpty())
        require(!sql.query("SELECT 1 FROM main.timer_command_outbox WHERE sessionUuid=? LIMIT 1", arrayOf(session)).use { it.moveToFirst() })
        val receipts = NextAcceptedTimerProofStore(db)
        val records = ids.map { id ->
            val receipt = receipts.read(access, id)
            require(receipt.command.sessionId == session && receipt.command.commandId == id)
            val origin = requireNotNull(requests.origin(NEXT_TIMER, id))
            val source = requireNotNull(roundTimerIntent(origin.intentJson))
            require(origin.kind == NEXT_TIMER && origin.requestId == id && origin.accountId == account &&
                source.capturedDeviceId == device && source.timer.command == receipt.command)
            require(NextRequestSql.rowHash(db, "next_rejections", "kind=? AND requestId=?", arrayOf(NEXT_TIMER, id)) == null)
            val head = requireNotNull(source.context.head)
            val birth = requireNotNull(receipt.challengeMetadata)
            require(birth.requireBirth("timer_session", session, head.activityUuid).head == head)
            val restart = source.restartFrontier?.let { reference ->
                val store = NextRestartStore(db)
                val receiptHash = store.accepted(access, reference).second
                val (plan, planHash) = store.acceptedPlan(access, reference)
                plan to "$receiptHash:$planHash"
            }
            var planProof: String? = null
            if (receipt.command.commandType == "start") {
                val watermark = requireNotNull(source.timer.planQueueWatermark)
                require(watermark >= 0)
                val acceptedPlan = source.timer.planPredecessorId?.let { predecessor ->
                    require(isContractUuid(predecessor))
                    val original = requireNotNull(requests.origin(NEXT_OPERATION, predecessor))
                    require(original.queueId in 1..watermark)
                    NextStructuralCausalStore(db).recoveryAcceptedPlan(predecessor, access)
                }
                planProof = acceptedPlan?.second
                (acceptedPlan?.first ?: restart?.first)?.let {
                    NextTimerOrderingStore.requirePlanPolicy(it, head.activityUuid, requireNotNull(source.timer.command.startPolicy))
                }
            }
            RemoteTimerRecord(receipt.command, requireNotNull(receipt.result.session), head,
                RemoteTimerSource(receipt.command.sequence, id, receipt.proof, RemoteTimerTerminalRules.birthHistoryHash(birth, head), planProof, restart?.second))
        }.sortedBy { it.command.sequence }
        // The immutable accepted start owns the historical parent. Its local numeric ID may later be reused.
        val activity = requireNotNull(records.first().command.activityUuid)
        return RemoteTimerTerminalRules.prefix(access, active, segments, activity, records)
    }
}
