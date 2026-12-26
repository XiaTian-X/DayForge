package com.dayforge

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.test.runner.MonitoringInstrumentation
import com.dayforge.ui.CheckCompanionFirstReadPhysicalTest
import dagger.hilt.android.testing.HiltTestApplication
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.rules.RuleChain
import org.junit.runner.Description
import org.junit.runners.model.Statement

/** One uninterrupted visit. The same fixture runs short controls in the ordinary suite. */
class CompanionPressureDriver : MonitoringInstrumentation() {
    private lateinit var args: Bundle

    override fun newApplication(cl: ClassLoader?, className: String?, context: Context?): Application =
        super.newApplication(cl, HiltTestApplication::class.java.name, context)

    override fun onCreate(arguments: Bundle?) {
        args = Bundle(requireNotNull(arguments))
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        super.onStart()
        val response = Bundle()
        var status = Activity.RESULT_CANCELED
        var progress: ReadingEvidence? = null
        try {
            check(Build.VERSION.SDK_INT >= 31)
            check(targetContext.packageName == "com.dayforge.testbed" && context.packageName == "com.dayforge.testbed.test")
            fun id(key: String) = requireNotNull(args.getString(key)).also { require(UUID.fromString(it).toString() == it) }
            val run = id("run")
            val nonce = id("nonce")
            val phase = requireNotNull(args.getString("phase"))
            require(run != nonce && phase in setOf("add", "unknown"))
            val directory = File(targetContext.noBackupFilesDir, "p4-pressure/$run")
            check(!directory.exists() && directory.mkdirs())
            val start = SystemClock.elapsedRealtime()
            val evidence = ReadingEvidence(directory, run, nonce)
            progress = evidence
            evidence.progress("setup")
            val fixture = CheckCompanionFirstReadPhysicalTest()
            val step = object : Statement() {
                override fun evaluate() {
                    var primary: Throwable? = null
                    try {
                        val journey = runBlocking {
                            withTimeout(1_500_000L) {
                                fixture.pressure(40, phase == "unknown", evidence::progress)
                            }
                        }
                        evidence.result.put("journey", journey)
                    } catch (failure: Throwable) {
                        primary = failure
                        throw failure
                    } finally {
                        try { fixture.close() } catch (cleanup: Throwable) {
                            if (primary == null) throw cleanup
                            primary.addSuppressed(cleanup)
                        }
                    }
                }
            }
            RuleChain.outerRule(fixture.widgets).around(fixture.epochs).around(fixture.hilt).around(fixture.compose)
                .apply(step, Description.createTestDescription(fixture.javaClass, "pressure"))
                .evaluate()
            check(fixture.epochs.cleanupCompleted)
            evidence.progress("cleaned")
            val elapsed = SystemClock.elapsedRealtime() - start
            check(elapsed in 1L..1_500_000L)
            evidence.result.put("phase", phase).put("elapsed_ms", elapsed).put("cleaned", true)
            response.putString("df_pressure", evidence.complete())
            status = Activity.RESULT_OK
        } catch (failure: Throwable) {
            response.clear()
            val location = generateSequence(failure) { it.cause }.take(4).joinToString(" / ") { cause ->
                val local = cause.stackTrace.filter { it.className.startsWith("com.dayforge.") }.take(3)
                cause.javaClass.simpleName + local.joinToString { "${it.fileName}:${it.lineNumber}" }
            }
            response.putString("df_pressure_error", "${progress?.stage ?: "startup"} $location")
        } finally {
            finish(status, response)
        }
    }
}
