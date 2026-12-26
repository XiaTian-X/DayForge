package com.dayforge

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Process
import android.util.AtomicFile
import androidx.test.runner.MonitoringInstrumentation
import com.dayforge.data.repository.nextRequestHash
import com.dayforge.widget.IsolatedWidgetRefreshRule
import dagger.hilt.android.testing.HiltTestApplication
import java.io.File
import java.util.UUID
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.rules.RuleChain
import org.junit.runner.Description
import org.junit.runners.model.Statement

/** Six processes in one isolated installation. Only the last one may return success. */
class CompanionContinuityProcessDriver : MonitoringInstrumentation() {
    private lateinit var args: Bundle
    private val phases = listOf("check", "running", "paused", "settled", "confirmed", "restored")

    override fun newApplication(cl: ClassLoader?, className: String?, context: Context?): Application =
        super.newApplication(cl, HiltTestApplication::class.java.name, context)

    override fun onCreate(arguments: Bundle?) {
        args = Bundle(requireNotNull(arguments))
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        super.onStart()
        val result = Bundle()
        var status = Activity.RESULT_CANCELED
        var checkpoint: File? = null
        try {
            check(targetContext.packageName == "com.dayforge.testbed" && context.packageName == "com.dayforge.testbed.test")
            val run = uuid("run")
            val nonce = uuid("nonce")
            val phase = requireNotNull(args.getString("phase"))
            val index = phases.indexOf(phase)
            require(index >= 0)
            val directory = File(targetContext.noBackupFilesDir, "p4-continuity/$run")
            if (index == 0) check(!directory.exists() && directory.mkdirs()) else check(directory.isDirectory)
            val pids = mutableListOf<Int>()
            var prior: JSONObject? = null
            var digest: Any = JSONObject.NULL
            for ((i, name) in phases.withIndex()) {
                check(!File(directory, "$name.left").exists())
                val file = File(directory, "$name.json")
                if (i >= index) {
                    check(!file.exists())
                    continue
                }
                val bytes = file.readBytes()
                val record = JSONObject(bytes.decodeToString())
                check(record.getString("run") == run && record.getString("nonce") == nonce && record.getString("phase") == name)
                check(record.get("previous_sha256") == digest)
                check(record.getJSONArray("prior_pids").toString() == JSONArray(pids).toString())
                pids += record.getInt("pid")
                digest = nextRequestHash(bytes)
                prior = record
            }
            val pid = Process.myPid()
            check(pids.all { it > 0 } && (pids + pid).distinct().size == index + 1)
            val record = JSONObject().put("run", run).put("nonce", nonce).put("phase", phase)
                .put("pid", pid).put("prior_pids", JSONArray(pids)).put("previous_sha256", digest)
            val output = File(directory, "$phase.json")
            val receipt = AtomicFile(output)
            checkpoint = output
            val terminal = phase == phases.last()
            val fixture = CompanionContinuityProcessFixture()
            val step = object : Statement() {
                override fun evaluate() {
                    runBlocking {
                        withTimeout(150_000) {
                            fixture.exercise(run, phase, prior, record)
                            val bytes = record.toString().encodeToByteArray()
                            val stream = receipt.startWrite()
                            try {
                                stream.write(bytes)
                                receipt.finishWrite(stream)
                            } catch (error: Throwable) {
                                receipt.failWrite(stream)
                                throw error
                            }
                            if (!terminal) {
                                // A timeout or any unwind disqualifies this checkpoint, even if its
                                // complete bytes were already visible to the host.
                                try {
                                    awaitCancellation()
                                } finally {
                                    check(File(directory, "$phase.left").createNewFile())
                                }
                            }
                            result.putString("df_continuity", bytes.decodeToString())
                        }
                    }
                }
            }
            RuleChain.outerRule(IsolatedWidgetRefreshRule()).around(fixture.hilt)
                .apply(step, Description.createTestDescription(CompanionContinuityProcessFixture::class.java, phase)).evaluate()
            check(terminal && result.containsKey("df_continuity"))
            status = Activity.RESULT_OK
        } catch (failure: Throwable) {
            result.clear()
            result.putString("df_continuity_error", failure.javaClass.name)
            val locations = generateSequence(failure) { it.cause }.take(4).joinToString(" / ") { cause ->
                val frames = cause.stackTrace.asSequence().filter { it.className.startsWith("com.dayforge.") }
                    .take(4).joinToString(",") { frame -> "${frame.fileName}:${frame.lineNumber}" }
                "${cause.javaClass.simpleName} $frames"
            }
            android.util.Log.e("CompanionContinuityDriver", "Continuity phase failed at $locations")
            checkpoint?.takeIf { it.exists() }?.let {
                File(it.parentFile, it.nameWithoutExtension + ".left").createNewFile()
            }
        } finally {
            finish(status, result)
        }
    }

    private fun uuid(name: String) = requireNotNull(args.getString(name)).also {
        require(UUID.fromString(it).toString() == it)
    }
}
