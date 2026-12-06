package com.dayforge.data.repository

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.ClassRule
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.rules.Timeout
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import org.junit.runners.model.Statement

/** Four bounded user journeys share one install, formal replica, test account and actual Hilt graph. */
@RunWith(ConfigPhasesRunner::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class RealBackendConfigPhasesTest {
    @Test(timeout = 150_000) fun phase1PublishSourceStructures() = active().execute(1)
    @Test(timeout = 150_000) fun phase2PublishFactsAndExport() = active().execute(2)
    @Test(timeout = 150_000) fun phase3ConfirmReplacementAndMaterials() = active().execute(3)
    @Test(timeout = 150_000) fun phase4AcceptAndVerifyReplacement() = active().execute(4)

    companion object {
        private val names = listOf("phase1PublishSourceStructures", "phase2PublishFactsAndExport",
            "phase3ConfirmReplacementAndMaterials", "phase4AcceptAndVerifyReplacement")
        @Volatile private var run: Run? = null
        private fun active() = requireNotNull(run) { "Full configuration acceptance class required" }

        @ClassRule @JvmField val allStages: TestRule = TestRule { base, description ->
            val statement = object : Statement() {
                override fun evaluate() {
                    val instrumentation = InstrumentationRegistry.getInstrumentation()
                    val args = InstrumentationRegistry.getArguments()
                    check(args.getString("dayforgeConfigStageContract") == "1" && args.getString("log") != "true")
                    check(description.children.map { it.methodName } == names) { "All four phases required" }
                    check(instrumentation.targetContext.packageName == "com.dayforge.testbed" && run == null)
                    val execution = Run(SystemClock.elapsedRealtime())
                    execution.evaluate(base)
                }
            }
            // Starts before any test component, file, socket or database is created, and includes cleanup.
            Timeout.seconds(630).apply(statement, description)
        }
    }

    private class Run(private val started: Long) {
        private val owner = RealBackendMaterialJointTest()
        private val steps = owner.ConfigSteps()
        @Volatile private var completed = 0
        @Volatile private var failed = false
        private var prior: ConfigStageEvidence? = null
        private var archive: File? = null
        private var archiveLength = 0
        private var archiveHash: String? = null

        fun evaluate(base: Statement) {
            // The Hilt rule and injection target must name the original @HiltAndroidTest class.
            val source = Description.createTestDescription(RealBackendMaterialJointTest::class.java, "configPhases")
            val runTests = object : Statement() {
                override fun evaluate() {
                    var primary: Throwable? = null
                    run = this@Run
                    try {
                        base.evaluate()
                        // AndroidJUnitRunner already recorded the original method failure. Detect a missing
                        // phase even when a runner claims success without executing all four.
                        if (!failed) check(completed == 4) { "Configuration phases did not all complete" }
                    } catch (error: Throwable) {
                        primary = error
                        throw error
                    } finally {
                        run = null
                        try {
                            owner.cleanup()
                            archive?.let { check(it.delete() || !it.exists()) { "Owned configuration archive did not close" } }
                        } catch (cleanup: Throwable) {
                            if (primary == null) throw cleanup else primary.addSuppressed(cleanup)
                        }
                    }
                }
            }
            owner.widgets.apply(owner.epochs.apply(owner.hilt.apply(runTests, source), source), source).evaluate()
        }

        fun execute(stage: Int) {
            check(!failed && completed == stage - 1) { "Previous configuration phase did not commit its evidence" }
            val remaining = 630_000L - (SystemClock.elapsedRealtime() - started)
            check(remaining > 0)
            try {
                owner.journey {
                    withTimeout(minOf(150_000L, remaining)) {
                        if (stage == 1) {
                            owner.prepareAccount("joint-config-phases")
                        } else {
                            val actual = steps.checkWireEvidence(stage - 1, archiveHash)
                            val previous = requireNotNull(prior)
                            assertSame(previous.room, actual.room)
                            assertEquals(previous, actual)
                            archive?.let {
                                check(it.length() == archiveLength.toLong())
                                val bytes = it.readBytes()
                                assertEquals(requireNotNull(archiveHash), digest(bytes))
                                steps.reopenExport(bytes)
                            }
                        }
                        when (stage) {
                            1 -> steps.publishStructures()
                            2 -> {
                                steps.publishFactsAndExport()
                                val bytes = steps.exportedBytes()
                                val root = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
                                val owned = File.createTempFile("dayforge-config-phases-", ".zip", root)
                                archive = owned
                                FileOutputStream(owned).use { it.write(bytes); it.fd.sync() }
                                assertArrayEquals(bytes, owned.readBytes())
                                archiveLength = bytes.size
                                archiveHash = digest(bytes)
                            }
                            3 -> steps.confirmAndCommitMaterials()
                            4 -> steps.acceptAndVerify()
                            else -> error("Unknown configuration phase")
                        }
                        val actual = steps.checkWireEvidence(stage, archiveHash)
                        prior?.let { previous ->
                            assertSame(previous.room, actual.room)
                            assertEquals(previous.authority, actual.authority)
                            assertEquals(previous.installation, actual.installation)
                            for ((table, rows) in previous.rows) {
                                assertEquals(rows, actual.rows.getValue(table).filterKeys { it in rows })
                            }
                        }
                        prior = actual
                    }
                }
                completed = stage
            } catch (error: Throwable) {
                failed = true
                throw error
            }
        }

        private fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
