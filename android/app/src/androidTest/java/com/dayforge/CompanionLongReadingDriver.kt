package com.dayforge

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.util.AtomicFile
import androidx.test.runner.MonitoringInstrumentation
import com.dayforge.widget.IsolatedWidgetRefreshRule
import dagger.hilt.android.testing.HiltTestApplication
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.rules.RuleChain
import org.junit.runner.Description
import org.junit.runners.model.Statement

/** A standalone wall-time journey. No JUnit method, no Compose test clock, no shortened session. */
class CompanionLongReadingDriver : MonitoringInstrumentation() {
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
            fun id(name: String) = requireNotNull(args.getString(name)).also { require(UUID.fromString(it).toString() == it) }
            val run = id("run")
            val nonce = id("nonce")
            require(run != nonce)
            val directory = File(targetContext.noBackupFilesDir, "p4-reading/$run")
            check(!directory.exists() && directory.mkdirs())
            val evidence = ReadingEvidence(directory, run, nonce)
            progress = evidence
            evidence.progress("setup")
            val fixture = CompanionLongReadingFixture()
            val step = object : Statement() {
                override fun evaluate() {
                    runBlocking {
                        withTimeout(1_980_000L) {
                            fixture.exercise(evidence)
                        }
                    }
                }
            }
            RuleChain.outerRule(IsolatedWidgetRefreshRule()).around(fixture.epochs).around(fixture.hilt)
                .apply(step, Description.createTestDescription(CompanionLongReadingFixture::class.java, "longReading"))
                .evaluate()
            check(fixture.epochs.cleanupCompleted)
            evidence.progress("cleaned")
            response.putString("df_long_reading", evidence.complete())
            status = Activity.RESULT_OK
        } catch (failure: Throwable) {
            response.clear()
            val location = generateSequence(failure) { it.cause }.take(4).joinToString(" / ") { cause ->
                val local = cause.stackTrace.filter { it.className.startsWith("com.dayforge.") }.take(3)
                cause.javaClass.simpleName + local.joinToString { "${it.fileName}:${it.lineNumber}" }
            }
            val detail = "${progress?.stage ?: "startup"} ${progress?.observation.orEmpty()} $location"
            android.util.Log.e("CompanionReading", detail)
            response.putString("df_long_reading_error", detail)
        } finally {
            finish(status, response)
        }
    }
}

internal class ReadingEvidence(val directory: File, private val run: String, private val nonce: String) {
    private val started = SystemClock.elapsedRealtime()
    private fun identity() = JSONObject().put("run", run).put("nonce", nonce).put("pid", Process.myPid())
    val result = identity()
    @Volatile var stage: String = "startup"
    @Volatile var observation: String = ""

    fun progress(stage: String) {
        this.stage = stage
        observation = ""
        val body = identity().put("stage", stage).put("elapsed_ms", SystemClock.elapsedRealtime() - started)
        store("progress.json", body.toString())
    }

    fun complete(): String = result.toString().also { store("result.json", it) }

    private fun store(name: String, text: String) {
        val file = AtomicFile(File(directory, name))
        val stream = file.startWrite()
        try {
            stream.write(text.encodeToByteArray())
            file.finishWrite(stream)
        } catch (failure: Throwable) {
            file.failWrite(stream)
            throw failure
        }
    }
}
