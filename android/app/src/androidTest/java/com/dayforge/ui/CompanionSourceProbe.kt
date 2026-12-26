package com.dayforge.ui

import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.ui.CompletionDeliveryTiming.Stage
import com.dayforge.ui.companion.CompanionActivity
import com.dayforge.ui.companion.CompanionAttempt
import com.dayforge.ui.companion.CompanionVisit
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*

/** Hold the first page input before source verification. Stop at admission, before any business call. */
internal class CompanionSourceProbe : CompletionDeliveryTiming {
    // The two page fixtures also exercise ordinary count feedback with no test barriers.
    @Volatile private var enabled = false
    private val started = CompletableDeferred<Unit>()
    private val release = CompletableDeferred<Unit>()
    private val admitted = CompletableDeferred<Unit>()
    private val finish = CompletableDeferred<Unit>()
    private val entered = mutableListOf<Long>()

    override suspend fun await(order: Long, stage: Stage, read: ((String) -> CompletionDeliveryTiming.Admission)?) {
        if (!enabled) return
        when (stage) {
            Stage.BEFORE_SOURCE -> {
                entered += order
                started.complete(Unit)
                release.await()
            }
            Stage.ADMITTED -> {
                admitted.complete(Unit)
                finish.await()
                throw CancellationException("End of the source admission probe")
            }
            Stage.BEFORE_PUBLICATION -> fail("Unexpected business call")
        }
    }

    suspend fun verify(submit: (CompanionAttempt) -> Unit, staleUndo: (CompanionAttempt) -> Unit) {
        val publication = DatabaseEpochPublication(Any(), { true }, { it(); true }, { it() })
        val selection = DatabaseObjectSelection.habit(17L, UUID.randomUUID().toString(), publication)
        val visit = CompanionVisit { true }
        fun input() = requireNotNull(visit.request(selection, "Stretch", CompanionActivity.CHECK) {})
        val first = input()
        enabled = true
        try {
            submit(first)
            started.await()
            repeat(3) { submit(input()) }
            staleUndo(input())
            assertEquals(listOf(first.order), entered)
            assertTrue(visit.awaitingSource)
            assertTrue(visit.pendingTurns().isEmpty())
            release.complete(Unit)
            admitted.await()
            assertFalse(visit.awaitingSource)
            assertSame(first, visit.pendingTurns().single())
            submit(input())
            assertFalse(visit.awaitingSource)
            assertSame(first, visit.pendingTurns().single())
            assertEquals(listOf(first.order), entered)
        } finally {
            release.complete(Unit)
            finish.complete(Unit)
            enabled = false
        }
        kotlinx.coroutines.yield()
        assertTrue(visit.pendingTurns().isEmpty())
    }
}
