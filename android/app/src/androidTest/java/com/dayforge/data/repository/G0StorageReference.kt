package com.dayforge.data.repository

import androidx.room.withTransaction
import com.dayforge.data.api.NextSyncHttp
import com.dayforge.data.api.dto.NextSyncPushRequest
import com.dayforge.data.api.dto.NextSyncPushResponse
import com.dayforge.data.api.encodeSyncRequest
import com.dayforge.data.local.CountTrustRuntime
import com.dayforge.data.local.HabitDatabase
import com.dayforge.data.local.LocalSyncAccess
import com.dayforge.data.local.TokenManager
import com.dayforge.data.local.entity.NextTransmissionEntity
import com.dayforge.domain.model.isContractUuid
import com.dayforge.domain.service.AccountSessionCoordinator

/**
 * Independent baseline for the G0 SQL experiments. Their byte-for-byte comparison
 * uses pre-round v5 inputs on both arms. Only an isolated Room owner and the
 * test's registered loopback listener can participate. The release sender still
 * rejects these exact inputs. Actual admission and replay use the journal reader.
 */
internal class G0StorageReference(
    private val db: HabitDatabase,
    private val tokens: TokenManager,
    private val sessions: AccountSessionCoordinator,
    private val http: NextSyncHttp
) {
    init {
        check(CountTrustRuntime.forDatabase(db) == null) { "G0_REFERENCE_REQUIRES_ISOLATED_OWNER" }
    }
    private val original = NextCoreRequestStore(db, tokens, sessions, http)
    private val proofs = NextOriginalRequestProofStore(db)
    private data class Frozen(val row: NextTransmissionEntity, val hash: String)

    private suspend fun authorize(access: LocalSyncAccess) {
        check(CountTrustRuntime.forDatabase(db) == null) { "G0_REFERENCE_REQUIRES_ISOLATED_OWNER" }
        if (!tokens.isCurrentSyncAuthorityForValidation(access)) {
            rejectNextRequest(NextRequestException.Reason.STALE_ACCESS)
        }
    }

    private suspend fun transmissionHash(id: String) =
        NextRequestSql.rowHash(db.openHelper.writableDatabase, "next_transmissions",
            "kind=? AND requestId=?", arrayOf(NEXT_OPERATION, id))

    private suspend fun freeze(access: LocalSyncAccess, requestedId: String, causal: NextStructuralCausalStore): Frozen =
        sessions.exclusive {
            authorize(access)
            db.withTransaction {
                NextChallengeStore(db).requirePlainInTransaction()
                val terminals = NextRecoveryAuditStore(db).validatedMembers(access)
                val source = requireNotNull(db.nextRequestDao().origin(NEXT_OPERATION, requestedId))
                require(roundOperationIntent(source.intentJson) == null)
                val restart = NextRestartBindingStore(db).requireReady(access, source)
                val imports = NextConfigImportBarrier(db)
                val requested = decodeNextOperationIntent(source.intentJson)
                require(imports.requireReady(requested, access) == null && imports.requiredContent.isEmpty())
                val id = causal.prepare(requestedId, access)
                val origin = proofs.liveOrigin(access, NEXT_OPERATION, id)
                require(roundOperationIntent(origin.intentJson) == null)
                val operation = decodeNextOperationIntent(origin.intentJson)
                require(operation.operationId == id && operation.action == "upsert")
                require(operation.entityType in setOf("metric", "activity_event", "metric_observation", "plan_node"))
                require(fixedMaterialAsset(operation) == null)
                val dao = db.nextRequestDao()
                val row = if (transmissionHash(id) == null) {
                    val queue = requireNotNull(db.syncOutboxDao().getById(origin.queueId))
                    NextTimerOrderingStore(db, tokens, sessions, original).requireStructureReady(queue, access)
                    val counts = NextCountOrderingStore(db, original)
                    counts.requireStructureReady(queue, access)
                    counts.requireFactReady(operation, access)
                    val device = requireNotNull(access.deviceId)
                    val bytes = encodeSyncRequest(NextSyncPushRequest.serializer(), NextSyncPushRequest(device, listOf(operation)))
                    NextTransmissionEntity(NEXT_OPERATION, id, origin.queueId, 5, origin.accountId,
                        requireNotNull(access.session.serverInstanceId), requireNotNull(access.session.syncEpoch),
                        device, nextRequestHash(bytes), bytes).also { dao.insertTransmission(it) }
                } else requireNotNull(dao.transmission(NEXT_OPERATION, id))
                proofs.journal(origin, row, access)
                val hash = requireNotNull(transmissionHash(id))
                val stored = requireNotNull(dao.transmission(NEXT_OPERATION, id))
                proofs.journal(origin, stored, access)
                check(stored.wireBytes.contentEquals(row.wireBytes))
                check(proofs.liveOrigin(access, NEXT_OPERATION, id) == origin)
                check(causal.resolve(requestedId, access) == id)
                check(NextRestartBindingStore(db).requireReady(access, source) == restart)
                check(imports.requireReady(requested, access) == null && imports.requiredContent.isEmpty())
                NextRequestSql.requireOutboxEnabled(db.openHelper.writableDatabase)
                check(NextRecoveryAuditStore(db).validatedMembers(access) == terminals)
                NextChallengeStore(db).requirePlainInTransaction()
                authorize(access)
                Frozen(stored, hash)
            }
        }

    suspend fun sendOperation(captured: LocalSyncAccess, operationId: String): NextCoreDelivery<NextSyncPushResponse>? {
        require(isContractUuid(operationId) && captured.deviceId != null)
        val access = captured.copy(capabilities = captured.capabilities.toSet())
        return http.session(access, requireFirstRelease = true) { channel ->
            G0HistoricalPush.requireListener(http, channel.origin)
            val causal = NextStructuralCausalStore(db, NextStructuralCausalStore.PureMemo())
            val frozen = freeze(access, operationId, causal)
            val result = G0HistoricalPush.send(http, channel.origin, access, frozen.row.wireBytes.copyOf())
            val id = frozen.row.requestId
            sessions.exclusive {
                authorize(access)
                db.withTransaction {
                    NextRecoveryAuditStore(db).validatedMembers(access)
                    NextChallengeStore(db).requirePlainInTransaction()
                    require(causal.resolve(id, access) == id)
                    val origin = proofs.liveOrigin(access, NEXT_OPERATION, id)
                    if (transmissionHash(id) != frozen.hash) rejectNextRequest(NextRequestException.Reason.SOURCE_CHANGED)
                    proofs.journal(origin, requireNotNull(db.nextRequestDao().transmission(NEXT_OPERATION, id)), access)
                    check(NextConfigImportBarrier(db).requireReady(decodeNextOperationIntent(origin.intentJson), access) == null)
                    authorize(access)
                }
            }
            NextCoreDelivery(access, id, result, frozen.hash)
        }
    }

    suspend fun acceptOperation(delivery: NextCoreDelivery<NextSyncPushResponse>) = original.acceptOperation(delivery)

    suspend fun sendAndAcceptOperation(access: LocalSyncAccess, operationId: String,
        beforeAcceptForTest: suspend (String) -> Unit = {}): NextOperationAcceptance? {
        val accepted = sessions.exclusive {
            authorize(access)
            db.withTransaction {
                NextChallengeStore(db).requirePlainInTransaction()
                val actual = NextStructuralCausalStore(db).resolve(operationId, access)
                NextRequestSql.rowHash(db, "next_acceptances", "kind=? AND requestId=?", arrayOf(NEXT_OPERATION, actual)) != null
            }
        }
        if (accepted) return original.sendAndAcceptOperation(access, operationId)
        return sendOperation(access, operationId)?.let {
            beforeAcceptForTest(it.requestId)
            original.acceptOperation(it)
        }
    }
}

internal fun NextCoreRequestFixture.historicalReference(http: NextSyncHttp): G0StorageReference {
    check(this is G0DomainFixture || this is G0SealedDomainFixture)
    check(app.packageName == "com.dayforge.testbed" && storage.isolatedBuilder != null)
    return G0StorageReference(db, tokens, sessions, http)
}
