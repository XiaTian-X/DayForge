package com.dayforge.data.repository

import android.os.SystemClock
import com.dayforge.data.local.PhysicalDatabaseRule
import java.util.concurrent.atomic.AtomicReference
import androidx.test.platform.app.InstrumentationRegistry
import java.io.Serializable
import org.junit.rules.TestRule
import org.junit.rules.Timeout
import org.junit.runners.model.Statement
import org.junit.runner.Description
import org.junit.runners.BlockJUnit4ClassRunner
import org.junit.runners.model.FrameworkMethod

/** AndroidX shards leaf descriptions by hash. Each complete group needs one process and Room file. */
class ConfigPhasesRunner(suite: Class<*>) : BlockJUnit4ClassRunner(suite) {
    init {
        require(suite == RealBackendConfigPhasesTest::class.java || suite == NextConfigDirectSenderPhasesTest::class.java)
    }

    private data class PhaseId(val suite: String, val method: String) : Serializable {
        override fun hashCode(): Int = suite.hashCode()
    }

    override fun describeChild(method: FrameworkMethod): Description {
        val original = super.describeChild(method)
        // JUnit's unique-ID overload with annotations takes a display name. Without
        // children the result is a test leaf, retaining the original method and class.
        return Description.createSuiteDescription(original.displayName,
            PhaseId(original.className, original.methodName), *method.annotations)
    }
}


private enum class PhysicalStageLifetime { UNSTARTED, OWNS_RESOURCES, CLOSED, SEALED }

/** JUnit's outer timeout interrupts its executor without joining it. Seal admission before returning
 * from an uncertain class so a later test cannot open/delete files while the timed-out owner drains. */
internal fun completeConfigPhaseRule(names: List<String>, seconds: Long, requireJointService: Boolean,
    execute: (Statement, Long, () -> Unit) -> Unit): TestRule = TestRule { base, description ->
    object : Statement() {
        override fun evaluate() {
            val lifetime = AtomicReference(PhysicalStageLifetime.UNSTARTED)
            val work = object : Statement() {
                override fun evaluate() {
                    val instrument = InstrumentationRegistry.getInstrumentation()
                    val args = InstrumentationRegistry.getArguments()
                    check(args.getString("log") != "true" && instrument.targetContext.packageName == "com.dayforge.testbed")
                    if (requireJointService) check(args.getString("dayforgeConfigStageContract") == "1")
                    check(description.children.map { it.methodName } == names) { "Full ordered configuration acceptance class required" }
                    PhysicalDatabaseRule.requireProcessCleanupClear()
                    check(lifetime.compareAndSet(PhysicalStageLifetime.UNSTARTED, PhysicalStageLifetime.OWNS_RESOURCES))
                    execute(base, SystemClock.elapsedRealtime()) {
                        lifetime.compareAndSet(PhysicalStageLifetime.OWNS_RESOURCES, PhysicalStageLifetime.CLOSED)
                    }
                }
            }
            try {
                Timeout.seconds(seconds).apply(work, description).evaluate()
                check(lifetime.get() == PhysicalStageLifetime.CLOSED) { "Physical phase cleanup was not confirmed" }
            } catch (failure: Throwable) {
                if (lifetime.getAndSet(PhysicalStageLifetime.SEALED) == PhysicalStageLifetime.OWNS_RESOURCES)
                    PhysicalDatabaseRule.preserveProcessCleanupFailure(failure)
                throw failure
            }
        }
    }
}
