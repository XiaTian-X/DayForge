package com.dayforge.data.repository

import android.os.SystemClock
import com.dayforge.data.local.HabitDatabase
import com.dayforge.data.local.LocalSyncAccess
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.ClassRule
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import org.junit.runners.model.MultipleFailureException
import org.junit.runners.model.Statement

internal data class DirectSenderEvidence(val room: HabitDatabase, val file: String, val access: LocalSyncAccess,
    val installation: String, val group: String, val archiveHash: String, val sourceProof: String, val stageOperations: Set<String>,
    val newGroupOperations: Set<String>, val rows: Map<String, Map<String, String>>)

/** Extra continuous physical evidence for the original direct-sender case. Uses its actual socket peer and files. */
@RunWith(ConfigPhasesRunner::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class NextConfigDirectSenderPhasesTest {
    @Test(timeout = 150_000) fun phase1CreateOriginalGroup() = selected().execute(1)
    @Test(timeout = 150_000) fun phase2AcceptDeletionPrerequisites() = selected().execute(2)
    @Test(timeout = 150_000) fun phase3VerifyGoalCreates() = selected().execute(3)
    @Test(timeout = 150_000) fun phase4VerifyFirstThreeActivityCreates() = selected().execute(4)
    @Test(timeout = 150_000) fun phase5VerifyLastThreeActivityCreates() = selected().execute(5)
    @Test(timeout = 150_000) fun phase6VerifyLinkCreates() = selected().execute(6)
    @Test(timeout = 150_000) fun phase7ReplayOriginalAckAgainstLaterGroup() = selected().execute(7)

    companion object {
        private val names = listOf("phase1CreateOriginalGroup", "phase2AcceptDeletionPrerequisites", "phase3VerifyGoalCreates",
            "phase4VerifyFirstThreeActivityCreates", "phase5VerifyLastThreeActivityCreates", "phase6VerifyLinkCreates",
            "phase7ReplayOriginalAckAgainstLaterGroup")
        @Volatile private var active: Run? = null
        private fun selected() = requireNotNull(active)
        @ClassRule @JvmField val allStages: TestRule = completeConfigPhaseRule(names, 930, requireJointService = false) { base, start, closed ->
            check(active == null)
            Run(start).evaluate(base, closed)
        }
    }

    private class Run(private val start: Long) {
        private val fixture = NextConfigReplacementRepositoryTest()
        private val scenario = fixture.DirectSenderSteps()
        private val owner = SupervisorJob()
        @Volatile private var passed = 0
        @Volatile private var failed = false
        private var previous: DirectSenderEvidence? = null

        fun evaluate(base: Statement, closed: () -> Unit) {
            val description = Description.createTestDescription(NextConfigReplacementRepositoryTest::class.java, "directSenderPhases")
            var businessFailure: Throwable? = null
            val runTests = object : Statement() {
                override fun evaluate() {
                    val errors = mutableListOf<Throwable>()
                    fixture.storage.ownRecoveryMethod(owner)
                    active = this@Run
                    try {
                        base.evaluate()
                        if (!failed) check(passed == names.size) { "Not all direct-sender phases ran" }
                    } catch (error: Throwable) {
                        businessFailure = error
                    } finally {
                        active = null
                        // Same child-before-parent @After order as the original JUnit case. The original
                        // recovery rule joins the registered owner before it permits cleanup or file deletion.
                        try { fixture.closeEditor() } catch (error: Throwable) { errors += error }
                        try { fixture.cleanup() } catch (error: Throwable) { errors += error }
                    }
                    MultipleFailureException.assertEmpty(errors)
                }
            }
            try {
                fixture.widgetRefresh.apply(fixture.storage.apply(runTests, description), description).evaluate()
                closed() // Only after the registered jobs, native Room owner, test files and widgets have closed.
            } catch (cleanup: Throwable) {
                businessFailure?.let { it.addSuppressed(cleanup); throw it }
                throw cleanup
            }
            businessFailure?.let { throw it }
        }

        fun execute(stage: Int) {
            check(!failed && passed == stage - 1) { "Original predecessor was missing or failed" }
            val remaining = 900_000L - (SystemClock.elapsedRealtime() - start)
            check(remaining > 0)
            try {
                runBlocking(owner) { withTimeout(minOf(150_000L, remaining)) {
                    if (stage == 1) {
                        fixture.setup()
                        fixture.openEditor()
                    } else {
                        val restored = scenario.evidence(stage - 1)
                        val old = requireNotNull(previous)
                        assertSame(old.room, restored.room)
                        assertEquals(old, restored)
                    }
                    when (stage) {
                        1 -> scenario.createOriginalGroup()
                        2 -> scenario.acceptDeletionPrerequisites()
                        3 -> scenario.verifyCreationPhase(3)
                        4 -> scenario.verifyActivityBatch(0)
                        5 -> scenario.verifyActivityBatch(3)
                        6 -> scenario.verifyCreationPhase(5)
                        7 -> scenario.replayAgainstLaterGroup()
                        else -> error("Unexpected direct sender stage")
                    }
                    val next = scenario.evidence(stage)
                    previous?.let { old ->
                        assertEquals(old.file, next.file); assertEquals(old.access, next.access)
                        assertEquals(old.installation, next.installation); assertEquals(old.group, next.group)
                        assertEquals(old.archiveHash, next.archiveHash); assertEquals(old.sourceProof, next.sourceProof)
                        if (stage in 3..6) {
                            assertNotSame(old.room, next.room)
                            assertFalse(old.room.isOpen)
                        } else assertSame(old.room, next.room)
                        for ((table, earlier) in old.rows) {
                            val current = next.rows.getValue(table)
                            assertEquals(earlier, current.filterKeys { it in earlier })
                            val added = current.keys - earlier.keys
                            when (table) {
                                "next_request_origins" -> assertEquals(next.newGroupOperations, added)
                                "next_transmissions" -> assertTrue(next.stageOperations.containsAll(added))
                                "next_acceptances" -> assertEquals(next.stageOperations, added)
                                else -> error("Unexpected journal in the stage evidence")
                            }
                        }
                    }
                    previous = next
                } }
                passed = stage
            } catch (error: Throwable) {
                failed = true
                throw error
            }
        }
    }
}
