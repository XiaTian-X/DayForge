package com.dayforge.domain.service

import com.dayforge.data.model.CheckFactChange
import com.dayforge.data.repository.CountCommandReceipt
import com.dayforge.data.repository.CountCommandStore
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * One page invocation, installed before calling the original writer. Its normal return
 * identifies what the early and final readers may display. Never carried by recovery,
 * serialized, or used to authorize a write. No receipt, account or callback is retained.
 */
internal class CompletionReceiptOrigin(
    private val habitId: Long, private val habitUuid: String
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CompletionReceiptOrigin> {
        suspend fun check(id: Long, uuid: String, change: CheckFactChange?) {
            if (change == null) return
            val origin = coroutineContext[Key] ?: return
            if (origin.habitId == id && origin.habitUuid == uuid && origin.result == null) {
                origin.result = Check(change.kind, change.factId)
            }
        }

        suspend fun count(id: Long, uuid: String, receipt: CountCommandReceipt?) {
            val origin = coroutineContext[Key] ?: return
            if (origin.habitId == id && origin.habitUuid == uuid && origin.result == null &&
                receipt?.committed is CountCommandStore.Committed) {
                origin.result = Count(receipt.commandId)
            }
        }
    }

    private sealed interface Result
    private data class Check(val kind: CheckFactChange.Kind, val id: Long?) : Result
    private data class Count(val command: String) : Result
    @Volatile private var result: Result? = null

    fun matches(change: CheckFactChange) = result == Check(change.kind, change.factId)
    fun matches(commandId: String) = result == Count(commandId)
}
