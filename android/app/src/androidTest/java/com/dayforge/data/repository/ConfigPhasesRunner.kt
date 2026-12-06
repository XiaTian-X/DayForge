package com.dayforge.data.repository

import java.io.Serializable
import org.junit.runner.Description
import org.junit.runners.BlockJUnit4ClassRunner
import org.junit.runners.model.FrameworkMethod

/** AndroidX shards leaf descriptions by hash. These four distinct methods need one process and Room file. */
class ConfigPhasesRunner(suite: Class<*>) : BlockJUnit4ClassRunner(suite) {
    init {
        require(suite == RealBackendConfigPhasesTest::class.java)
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
