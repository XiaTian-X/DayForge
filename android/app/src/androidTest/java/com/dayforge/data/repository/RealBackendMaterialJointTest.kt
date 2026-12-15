package com.dayforge.data.repository

import android.util.Base64
import android.os.SystemClock
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.ListenableWorker.Result
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.dayforge.data.api.NextSyncHttp
import com.dayforge.data.api.NextSyncHttpFailure
import com.dayforge.data.appearance.*
import com.dayforge.data.local.*
import com.dayforge.data.local.PreferencesManager
import com.dayforge.data.local.TokenManager
import com.dayforge.data.local.entity.MetricEntity
import com.dayforge.data.model.*
import com.dayforge.domain.appearance.SavedThemeSelection
import com.dayforge.domain.appearance.ThemeVersionRef
import com.dayforge.domain.model.*
import com.dayforge.domain.service.*
import com.dayforge.sync.AccountIconWorker
import com.dayforge.sync.AutoSyncWorker
import com.dayforge.widget.IsolatedWidgetRefreshRule
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import io.mockk.coEvery
import io.mockk.mockk
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.runner.RunWith

/** Production Hilt/Worker entry points and actual owned FastAPI. Worker parameters alone are fake;
 * no mock HTTP/repository/transfer callback. Not WorkManager scheduling or manual UI acceptance.
 */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class RealBackendMaterialJointTest {
    @get:Rule(order = 0) val widgets = IsolatedWidgetRefreshRule()
    @get:Rule(order = 1) val epochs = PhysicalDatabaseEpochFixture().also { fixture ->
        fixture.beforeCleanup = { ownerFailure?.let { failure -> throw failure }; check(ownersClosed) { "MATERIAL_JOINT_OWNERS_NOT_JOINED" } }
        fixture.beforeDatabaseDeletion = {
            check(ownersClosed && fixture.host.lifecycleEnded)
            val owned = File(app.filesDir, "account-icons-v1")
            assertTrue(!owned.exists() || owned.deleteRecursively())
        }
    }
    @get:Rule(order = 2) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 3) val testName = TestName()
    @Inject lateinit var icons: AccountIconController
    @Inject lateinit var themes: DeviceThemeController
    @Inject lateinit var tokens: TokenManager
    @Inject lateinit var sessions: AccountSessionCoordinator
    @Inject lateinit var preferences: PreferencesManager
    @Inject internal lateinit var jointLogin: com.dayforge.data.repository.FirstReleaseJointLogin
    @Inject lateinit var business: BusinessSyncRepository
    @Inject internal lateinit var materialHttp: AccountIconHttp
    @Inject internal lateinit var http: NextSyncHttp
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext
    private val graph get() = epochs.host.boundGraph()
    private val db get() = graph.database
    private val habits get() = graph.habitRepository
    private val metrics get() = graph.metricRepository
    private val creator get() = graph.nextObjectCreator
    private val exports get() = graph.nextConfigExportRepository
    private val imports get() = graph.nextConfigImportRepository
    private var connected = false
    private val methodOwnerMonitor = Any()
    private var methodClosing = false
    private var methodJob: Job? = null
    private var ownersClosed = false
    private var ownerFailure: Throwable? = null
    internal fun <T> journey(block: suspend CoroutineScope.() -> T): T = runBlocking {
        val running = requireNotNull(currentCoroutineContext()[Job])
        synchronized(methodOwnerMonitor) {
            // JUnit timeout cleanup may run before this worker reaches registration.
            check(!methodClosing && methodJob?.isCompleted != false) { "JOINT_METHOD_REGISTRATION_CLOSED" }
            methodJob = running
        }
        block()
    }
    private suspend fun <T> current(block: suspend () -> T): T = epochs.host.withGraph { block() }
    private val wire = Json { encodeDefaults = true }
    private var installedTheme: ThemeVersionRef? = null
    private suspend fun <T> step(name: String, timeout: Long = 30_000, block: suspend () -> T): T {
        val started = SystemClock.elapsedRealtime()
        android.util.Log.i("MaterialJoint", "Starting $name")
        var completed = false
        return try { withTimeout(timeout) { current { block() } }.also { completed = true } }
        catch (error: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("Joint step timed out: $name", error)
        } finally {
            // Monotonic durations and fixture step names only, never credentials or payloads.
            android.util.Log.i("MaterialJoint", "${if (completed) "Completed" else "Failed"} $name in " +
                "${SystemClock.elapsedRealtime() - started}ms")
        }
    }
    private fun id(n: Int) = "ac370000-0000-4000-8000-${n.toString(16).padStart(12, '0')}"
    private val light = """<svg width="1" height="1"><rect width="1" height="1" fill="#ff0000"/></svg>""".toByteArray()
    private val dark = """<svg width="1" height="1"><rect width="1" height="1" fill="#00ff00"/></svg>""".toByteArray()
    private val png by lazy {
        val text = instrumentation.context.assets.open("next/png.json").bufferedReader().use { it.readText() }
        Base64.decode(Json.parseToJsonElement(text).jsonArray.first().jsonObject.getValue("png").jsonPrimitive.content, Base64.DEFAULT)
    }
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun blob(bytes: ByteArray, media: String = "image/svg+xml") = IconBlob(hash(bytes), bytes.size, media, 1, 1)
    private val pack get() = IconPack("dayforge.icon-pack", 1, id(100), 1, "Actual joint style",
        listOf(IconAsset(id(10), "Template SVG", "general", "template", blob(light), blob(dark)),
            IconAsset(id(11), "Original PNG", "general", "original", blob(png, "image/png"), null),
            IconAsset(id(12), "Task SVG", "task", "template", blob(light), null)),
        mapOf("habit.exercise" to id(10), "metric.weight" to id(11), "task.shopping" to id(12)), null)

    @Before fun setup() = runBlocking { prepareAccount(if (testName.methodName.contains("Config")) "joint-config" else "joint-material") }

    internal suspend fun prepareAccount(name: String) {
        check(app.packageName == "com.dayforge.testbed")
        val port = requireNotNull(InstrumentationRegistry.getArguments().getString("dayforgeJointPort")).toInt()
        require(port in 1024..65535)
        assertFalse(app.getDatabasePath(AccountIconDatabase.NAME).exists())
        hilt.inject(); epochs.connect(); connected = true
        sessions.exclusive { tokens.clearTokens() }
        epochs.clearAndAwaitReplacement()
        login(name)
    }

    private suspend fun login(name: String) {
        jointLogin.login(name)
        step("authenticated bootstrap", 60_000) { jointLogin.confirm(business) }
        assertNotNull(tokens.localIconAccess())
    }

    @After fun cleanup() = runBlocking<Unit> {
        val ownedMethod = synchronized(methodOwnerMonitor) {
            methodClosing = true
            methodJob
        }
        try {
            withTimeout(5_000) { ownedMethod?.cancelAndJoin() }
            check(ownedMethod?.isCompleted != false)
            if (::icons.isInitialized) { icons.awaitImages(); icons.close() }
            if (::themes.isInitialized) {
                try {
                    installedTheme?.let { themes.delete(it, requireNotNull(themes.catalog()).revision) }
                } finally { withTimeout(5_000) { themes.close() } }
            }
            if (connected) { shutdownTestHost(epochs.host); check(epochs.host.lifecycleEnded) }
            if (::tokens.isInitialized) sessions.exclusive { tokens.clearTokens() }
            if (::preferences.isInitialized) {
                jointLogin.restoreRoutes()
            }
            check(app.packageName == "com.dayforge.testbed")
            ownersClosed = true
            // EpochFixture deletes the closed icon/main DBs; owned files wait for its same known-close callback.
        } catch (failure: Throwable) { ownerFailure = failure; throw failure }
    }

    private suspend fun install(): AccountIconContext {
        val context = icons.capture()
        val bytes = ByteArrayOutputStream().also { output -> ZipOutputStream(output).use { zip ->
            val images = listOf(light, dark, png).distinctBy(::hash).map { "blobs/${hash(it)}" to it }
            for ((name, value) in listOf("manifest.json" to wire.encodeToString(pack).toByteArray()) + images) {
                zip.putNextEntry(ZipEntry(name)); zip.write(value); zip.closeEntry()
            }
        } }.toByteArray()
        val archive = ValidatedIconPack.read { ByteArrayInputStream(bytes) }
        val receipt = icons.install(AccountIconPackPreview(context, archive))
        assertEquals(IconPackVersion(pack.packId, 1), receipt.version)
        assertNull(icons.library(context).selection.pack)
        assertTrue(icons.transferJobs(context).any { it.state == IconTransferState.PENDING })
        icons.select(context, icons.library(context).selection.generation, receipt.version)
        return context
    }

    private suspend fun materialWorker() = AccountIconWorker(app, mockk<WorkerParameters>(relaxed = true)).doWork()
    private suspend fun businessWorker() = AutoSyncWorker(app, mockk<WorkerParameters>(relaxed = true)).doWork()
    /** Observe the exception that this single Worker classifies; delegate the actual sync and all I/O to Hilt. */
    private suspend fun requireReplacementWorkerSuccess(context: AccountIconContext, plan: List<ConfigNetworkStep>,
        witnessWholeUpload: Boolean = false) {
        val observed = mockk<BusinessSyncRepository>()
        val calls = AtomicInteger()
        val stage = AtomicReference("enter")
        val upload = AtomicReference("none")
        val diagnostic = AtomicReference("none")
        coEvery { observed.sync(any(), null) } coAnswers {
            calls.incrementAndGet()
            val progress = firstArg<(SyncProgress) -> Unit>()
            try {
                business.sync(progress = { current ->
                    stage.set(current.javaClass.simpleName)
                    if (current is SyncProgress.UploadingChanges) upload.set("${current.current}/${current.total}")
                    progress(current)
                })
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (error: Exception) {
                // Only exception types, bounded protocol status and numeric progress. Messages may contain personal data.
                var category = generateSequence<Throwable>(error) { it.cause }.take(5)
                    .joinToString("/") { it.javaClass.simpleName }
                if (error is NextSyncHttpFailure) {
                    val code = error.code?.takeIf { it in setOf("MISSING_PREDECESSOR", "OPERATION_IN_PROGRESS",
                        "SERVER_IDENTITY_MISMATCH", "SYNC_EPOCH_MISMATCH") } ?: "other"
                    category += "/HTTP-${error.status}-$code"
                }
                diagnostic.set(category)
                throw error
            }
        }
        val dependencies = object : AutoSyncWorker.AutoSyncWorkerEntryPoint {
            override fun tokenManager() = tokens
            override fun businessSyncRepository() = observed
        }
        fun progressSummary() = "Worker calls=${calls.get()} stage=${stage.get()} upload=${upload.get()} failure=${diagnostic.get()}"
        val outcome = try {
            step("replacement business acknowledgements", 90_000) {
                AutoSyncWorker(app, mockk<WorkerParameters>(relaxed = true)) { dependencies }.doWork()
            }
        } catch (failure: AssertionError) {
            if (failure.cause is TimeoutCancellationException) {
                // Capture progress even if the surrounding phase also expires and no Room read is possible.
                val state = progressSummary()
                android.util.Log.w("MaterialJoint", state)
                failure.addSuppressed(AssertionError(state))
                if (currentCoroutineContext().isActive) {
                    try {
                        val local = replacementDiagnostic(context, plan)
                        android.util.Log.w("MaterialJoint", local)
                        failure.addSuppressed(AssertionError(local))
                    } catch (cancelled: CancellationException) {
                        failure.addSuppressed(cancelled)
                    }
                }
            }
            throw failure
        }
        assertEquals("Worker must issue exactly one production business sync", 1, calls.get())
        val remaining = if (outcome == Result.success()) "" else replacementDiagnostic(context, plan)
        assertEquals("${progressSummary()}; $remaining", Result.success(), outcome)
        if (witnessWholeUpload) assertEquals("The observed Worker did not upload the complete original group",
            "${plan.size}/${plan.size}", upload.get())
    }

    /** A read after the one attempt ended, constrained to the same user/device and the ten frozen IDs.
     * Existence flags describe local persistence at observation time; they grant no application authority. */
    private suspend fun replacementDiagnostic(context: AccountIconContext, plan: List<ConfigNetworkStep>): String {
        return try {
            withTimeoutOrNull(3_000) { current { sessions.exclusive {
                val access = requireNotNull(tokens.localSyncAccess())
                val installation = requireNotNull(tokens.registeredInstallationId())
                check(access.session == context.access.session && access.deviceId == context.access.deviceId && plan.size == 10)
                val snapshot = db.withTransaction {
                    val sql = db.openHelper.writableDatabase
                    val cursor = db.nextSyncStateDao().rows().single()
                    check(cursor.accountId == access.session.authentication.userId &&
                        cursor.serverInstanceId == access.session.serverInstanceId && cursor.syncEpoch == access.session.syncEpoch &&
                        cursor.deviceId == access.deviceId && cursor.challengeContract == 1)
                    val outputs = plan.mapIndexed { index, item ->
                        currentCoroutineContext().ensureActive()
                        val flags = sql.query("""
                            WITH selected(id) AS (SELECT COALESCE(
                                (SELECT replacementId FROM next_structural_supersessions WHERE originalId=?), ?))
                            SELECT EXISTS(SELECT 1 FROM sync_outbox WHERE operationId=selected.id),
                              EXISTS(SELECT 1 FROM next_transmissions WHERE kind=? AND requestId=selected.id),
                              EXISTS(SELECT 1 FROM next_acceptances WHERE kind=? AND requestId=selected.id)
                            FROM selected
                        """.trimIndent(), arrayOf<Any>(item.operationId, item.operationId, NEXT_OPERATION, NEXT_OPERATION)).use { row ->
                            check(row.moveToFirst())
                            "${row.getInt(0)}/${row.getInt(1)}/${row.getInt(2)}"
                        }
                        "${index + 1}:${item.phase}:${item.entityType}/${item.action}=$flags"
                    }
                    "Local post-attempt cursor=${cursor.cursor}; queued/sent/accepted: ${outputs.joinToString("; ")}"
                }
                check(tokens.isCurrentSyncAuthority(access) && tokens.registeredInstallationId() == installation)
                snapshot
            } } } ?: "Local post-attempt read exceeded 3000ms"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            "Local post-attempt read unavailable (${error.javaClass.simpleName})"
        }
    }

    private val materialComplete get() = Result.success(workDataOf(AccountIconWorker.STATUS to "COMPLETE"))
    private suspend fun materialDone(context: AccountIconContext) {
        suspend fun <T> observe(label: String, work: suspend () -> T, summary: (T) -> String): T {
            android.util.Log.i("MaterialJoint", "$label event=start")
            val started = SystemClock.elapsedRealtime()
            val result = try {
                work()
            } catch (failure: Throwable) {
                val elapsed = SystemClock.elapsedRealtime() - started
                val event = if (failure is CancellationException) "cancelled" else "threw"
                android.util.Log.i("MaterialJoint", "$label event=$event elapsed_ms=$elapsed")
                throw failure
            }
            val elapsed = SystemClock.elapsedRealtime() - started
            android.util.Log.i("MaterialJoint", "$label event=returned elapsed_ms=$elapsed ${summary(result)}")
            return result
        }

        var outcome: Result = Result.retry()
        repeat(3) { index ->
            if (outcome != materialComplete) {
                outcome = observe("material-worker attempt=${index + 1}", { materialWorker() }) { returned ->
                    when (returned) {
                        Result.retry() -> "result=retry"
                        materialComplete -> "result=complete"
                        else -> "result=unexpected"
                    }
                }
                assertTrue(outcome == Result.retry() || outcome == materialComplete)
            }
        }
        assertEquals(materialComplete, outcome)
        val jobs = observe("material-job-read", { icons.transferJobs(context) }) { rows ->
            val counts = rows.groupingBy { it.state }.eachCount()
            "pending=${counts[IconTransferState.PENDING] ?: 0} sending=${counts[IconTransferState.SENDING] ?: 0} " +
                "blocked=${counts[IconTransferState.BLOCKED] ?: 0} complete=${counts[IconTransferState.COMPLETE] ?: 0}"
        }
        assertTrue(jobs.isNotEmpty()); assertTrue(jobs.all { it.state == IconTransferState.COMPLETE })
    }

    @Test fun realMaterialWorkersUploadAndColdDownloadBothFormatsWithoutSharingAccountPixels() = journey<Unit> {
        val context = install()
        val metric = current { metrics.createMetric(MetricEntity(name = "pending material metric", unit = "kg", decimalPlaces = 0,
            iconResId = 0, colorHex = "#123456", appearance = ObjectAppearance(IconReference.Asset(id(11)), "#123456", "theme")),
            creationAuthority = creator.capture()) }
        assertEquals(Result.retry(), step("ordinary reference waits for declaration", 30_000) { businessWorker() })
        assertTrue(current { db.syncOutboxDao().getAll().isNotEmpty() })
        assertTrue(current { db.nextSyncStateDao().rejections().isEmpty() })
        materialDone(context)
        assertEquals(Result.success(), step("ordinary reference acknowledgement", 30_000) { businessWorker() })
        assertNotNull(current { db.metricDao().getMetricById(metric) })
        // Replay stability belongs to the material scenario, not every configuration prerequisite.
        val jobs = icons.transferJobs(context)
        assertEquals(materialComplete, materialWorker())
        assertEquals(jobs, icons.transferJobs(context))
        val loaded = themes.current()
        val handle = icons.referenceImage()
        try {
            icons.loadReference(handle, requireNotNull(handle.requests.value), IconReference.Role("habit.exercise"), false,
                loaded.saved.selection.light, false, IconRasterSize(8, 8), loaded.light.material.getValue("primary"))
            val image = (handle.state.value as IconImageState.Ready).raster
            assertEquals(loaded.light.material.getValue("primary"), image.bitmap.getPixel(4, 4))

            // A second empty, on-disk material replica downloads only from the actual server.
            // Same production classes, explicit test-owned lifetime; not a second production Hilt graph.
            val directory = Files.createTempDirectory(app.filesDir.toPath(), "actual-material-replica-").toFile()
            val name = "actual_material_replica_${System.nanoTime()}"
            val replica = Room.databaseBuilder(app, AccountIconDatabase::class.java, name).build()
            try {
                val metadata = AccountIconRepository(replica, tokens, sessions)
                val store = AccountIconStore(metadata, AccountIconFiles(directory))
                val queue = AccountIconTransfers(replica, metadata, store)
                val producer = AccountIconImport(metadata, store, queue)
                val renderer = AccountIconRenderer(metadata, store)
                val runtime = AccountIconRuntime(metadata, store, renderer, producer,
                    AccountIconDocuments(producer, app.contentResolver), replica::close)
                assertTrue(metadata.library(context).packs.isEmpty())
                assertEquals(IconMaterialOutcome.RETRY, runtime.synchronize(context, materialHttp)) // catalog commits download intents
                assertEquals(pack, metadata.pack(context, pack.packId, 1))
                assertNull(metadata.selection(context).pack) // remote catalog never selects a style
                assertEquals(IconMaterialOutcome.COMPLETE, runtime.synchronize(context, materialHttp))
                assertTrue(queue.jobs(context).all { it.kind == IconTransferKind.DOWNLOAD && it.state == IconTransferState.COMPLETE })
                for (asset in pack.assets) for (variant in listOfNotNull(asset.light, asset.dark)) {
                    val expected = listOf(light, dark, png).single { hash(it) == variant.sha256 }
                    assertArrayEquals(expected, store.read(context, asset.assetId, variant.sha256))
                }
                store.select(context, 0, IconPackVersion(pack.packId, 1))
                val darkImage = renderer.renderReference(context, IconReference.Role("habit.exercise"), false,
                    loaded.saved.selection.dark, true, IconRasterSize(8, 8), loaded.dark.material.getValue("primary"))
                assertEquals(blob(dark), darkImage.raster!!.blob)
                assertEquals(loaded.dark.material.getValue("primary"), darkImage.raster.bitmap.getPixel(4, 4))
                val original = renderer.renderReference(context, IconReference.Role("metric.weight"), false,
                    loaded.saved.selection.light, false, IconRasterSize(8, 8), 0xff0000ff.toInt())
                assertEquals(0xffff0000.toInt(), original.raster!!.bitmap.getPixel(4, 4))
            } finally {
                replica.close()
                assertTrue(app.deleteDatabase(name) || !app.getDatabasePath(name).exists())
                assertTrue(directory.deleteRecursively())
            }
            sessions.exclusive { tokens.clearTokens() }
            assertEquals(IconImageState.Empty, handle.state.value)
            epochs.clearAndAwaitReplacement()
            login("joint-core")
            assertNotEquals(context.namespace.accountId, icons.capture().namespace.accountId)
            assertTrue(icons.library(icons.capture()).packs.isEmpty())
            assertTrue(runCatching { icons.library(context) }.isFailure)
            assertEquals(IconImageState.Empty, handle.state.value)
        } finally { handle.close() }
    }

    // User-approved complete-chain exception, measured local commit near 148s on MI6.
    // All other cases keep the runner default 150s; per-phase guards and batch budget stay bounded.
    @Test(timeout = 300_000) fun realConfigReplacementKeepsAppearanceDefinitionsButUsesNewIdentitiesAndActualBusinessAcks() = journey<Unit> {
        ConfigSteps().apply {
            publishStructures()
            publishFactsAndExport()
            confirmAndCommitMaterials()
            acceptAndVerify()
        }
    }

    /** One set of real product operations and original assertions for both physical acceptance entrances. */
    internal inner class ConfigSteps {
        private lateinit var context: AccountIconContext
        private lateinit var themeBefore: SavedThemeSelection
        private var metric = 0L
        private var check = 0L
        private var once = 0L
        private lateinit var originalIds: Set<String>
        private lateinit var source: ValidatedConfigBundle
        private lateinit var oldAssets: Set<String>
        private lateinit var oldPackSelection: AccountIconSelection
        private lateinit var importId: String
        private lateinit var mappedTheme: ValidatedTheme
        private lateinit var receipt: NextConfigImportReceipt
        private lateinit var replacementPlan: List<ConfigNetworkStep>

        internal suspend fun publishStructures() {
            context = step("source pack installation") { install() }
            step("source material acknowledgements", 60_000) { materialDone(context) }
            themeBefore = themes.current().saved
            metric = step("source metric creation") { metrics.createMetric(MetricEntity(name = "joint config metric", unit = "kg", decimalPlaces = 3,
                iconResId = 0, colorHex = "#123456", appearance = ObjectAppearance(IconReference.Asset(id(11)), "#123456", "object")),
                creationAuthority = creator.capture()) }
            val goal = HabitDraft(name = "joint config goal", habitType = HabitType.GOAL,
                appearance = ObjectAppearance(IconReference.Role("goal.default"), "#123456", "theme"))
            step("source goal creation") { habits.createGoal(goal, emptyList(), creationAuthority = creator.capture()) }
            check = step("source habit creation") { habits.createHabit("joint config habit", "", HabitType.CHECK_IN, 0, "#123456", HabitSchedule.Daily,
                parentHabitId = goal.id, targetCycles = 3, completionPolicy = "recurring",
                appearance = ObjectAppearance(IconReference.Role("habit.exercise"), "#123456", "theme"),
                selectedMetricIds = setOf(metric), creationAuthority = creator.capture()) }
            once = step("source one-time item creation") { habits.createHabit("joint config once", "", HabitType.CHECK_IN, 0, "#123456", HabitSchedule.Once(),
                failMode = FailMode.LOOSE, completionPolicy = "one_and_done",
                appearance = ObjectAppearance(IconReference.Role("task.shopping"), "#123456", "theme"), creationAuthority = creator.capture()) }
            assertEquals(Result.success(), step("source structure acknowledgements", 90_000) { businessWorker() })
        }

        internal suspend fun publishFactsAndExport() {
            step("source historical facts") {
                habits.logCompletion(app, check); habits.logCompletion(app, once)
                metrics.recordValue(metric, 12.125, "excluded historical fact")
            }
            assertEquals(Result.success(), step("source fact acknowledgements", 90_000) { businessWorker() })
            originalIds = current { db.habitDao().getAllHabitsOnce().map { it.uuid }.toSet() }
            val onceId = current { requireNotNull(habits.getHabitById(once)).uuid }
            val default = step("default configuration export") { exports.publish(exports.prepare()) { it } }
            assertFalse(default.manifest.nodes.any { it.name == "joint config once" })
            source = step("explicit configuration export") {
                exports.publish(exports.prepare(setOf(onceId), listOf(themeBefore.selection.light))) { it }
            }
            assertEquals(3, source.manifest.nodes.size)
            assertEquals(1, source.manifest.metrics.size); assertEquals(1, source.manifest.links.size)
            oldAssets = source.manifest.iconPack!!.assets.map { it.assetId }.toSet()
            oldPackSelection = icons.library(context).selection
        }

        internal suspend fun confirmAndCommitMaterials() {
            val preview = step("replacement preview") { imports.previewReplacement(source) }
            assertTrue(preview.eligible)
            importId = step("replacement confirmation") { imports.confirmReplacement(preview) }
            val themesToInstall = step("mapped theme preparation") {
                imports.prepareThemeInstall(importId, source, setOf(themeBefore.selection.light), context)
            }
            mappedTheme = themesToInstall.single()
            assertNotEquals(themeBefore.selection.light.themeId, mappedTheme.definition.themeId)
            step("mapped theme installation") { themes.install(mappedTheme) }
            installedTheme = ThemeVersionRef(mappedTheme.definition.themeId, 1)
            receipt = step("replacement local commit") {
                imports.resume(importId, ValidatedConfigBundle.parse(source.exportBytes()), context)
            }
            assertEquals(3, receipt.nodes); assertEquals(1, receipt.metrics); assertEquals(1, receipt.links)
            assertEquals(ConfigImportPhase.LOCAL_COMMITTED, current { imports.progress(importId)!!.phase })
            step("replacement delete waits for content") {
                replacementPlan = sessions.exclusive { db.withTransaction { NextConfigImportStore(db).network(importId).plan.steps.toList() } }
                val first = replacementPlan.first()
                val sender = NextCoreRequestStore(db, tokens, sessions, http, AccountMaterialDependencyGate(icons))
                try {
                    sender.sendOperation(requireNotNull(tokens.localSyncAccess()), first.operationId)
                    fail("Delete must wait for the cloned material content")
                } catch (_: NextMaterialPending) { /* Local waiting, not a server rejection. */ }
                assertTrue(current { db.nextSyncStateDao().rejections().isEmpty() })
                val before = requireNotNull(http.session(requireNotNull(tokens.localSyncAccess())) { it.roundBootstrap() })
                assertEquals(originalIds, before.changes.filter { it.entityType == "plan_node" }.map { it.entityUuid }.toSet())
            }
            step("replacement material acknowledgements", 60_000) { materialDone(context) }
        }

        /** Read an already committed Room cursor; never issue HTTP or change the ongoing import. */
        private suspend fun workerCursor(): ConfigWorkerCursor = current { sessions.exclusive {
            val access = requireNotNull(tokens.localSyncAccess())
            val installation = requireNotNull(tokens.registeredInstallationId())
            check(access.session == context.access.session && access.deviceId == context.access.deviceId)
            val proof = db.withTransaction {
                val state = NextChallengeStore(db).activeInTransaction(access).first
                check(state.accountId == access.session.authentication.userId && state.serverInstanceId == access.session.serverInstanceId &&
                    state.syncEpoch == access.session.syncEpoch && state.deviceId == access.deviceId && state.challengeContract == 1)
                val accepted = db.openHelper.readableDatabase.query(
                    "SELECT requestId FROM next_acceptances WHERE kind=? ORDER BY requestId", arrayOf(NEXT_OPERATION)
                ).use { rows -> buildSet {
                    while (rows.moveToNext()) {
                        check(rows.getType(0) == android.database.Cursor.FIELD_TYPE_STRING)
                        val id = rows.getString(0)
                        check(isContractUuid(id) && add(id))
                    }
                } }
                ConfigWorkerCursor(db, access, installation, state.generation, state.cursor, accepted)
            }
            check(tokens.isCurrentSyncAuthority(access) && tokens.registeredInstallationId() == installation)
            proof
        } }

        internal suspend fun acceptAndVerify(witnessWorkerCursor: Boolean = false) {
            val before = if (witnessWorkerCursor) workerCursor() else null
            // Multiple original requests plus profile validation, not one potentially stuck HTTP call.
            requireReplacementWorkerSuccess(context, replacementPlan, witnessWholeUpload = before != null)
            if (before != null) {
                // This is before the terminal bootstrap, replay and second sync. Those cannot satisfy this witness.
                val after = workerCursor()
                assertSame(before.room, after.room)
                assertEquals(before.access, after.access)
                assertEquals(before.installation, after.installation)
                val assigned = replacementPlan.map { it.operationId }.toSet()
                check(receipt.importId == importId && assigned.size == 10 && before.accepted.size == 8 &&
                    before.accepted.intersect(assigned).isEmpty() && after.accepted == before.accepted + assigned)
                check(after.generation > before.generation && after.cursor > before.cursor)
                val auth = after.access.session
                val fields = listOf("dayforge-config-worker-cursor-v1", auth.authentication.userId,
                    requireNotNull(auth.serverInstanceId), requireNotNull(auth.syncEpoch), requireNotNull(after.access.deviceId),
                    after.installation, before.cursor.toString(), after.cursor.toString()) + before.accepted.sorted() + assigned.sorted()
                val digest = hash(fields.joinToString("\n").toByteArray(Charsets.UTF_8))
                android.util.Log.i("ConfigCursorProof", "v1 ${before.cursor} ${after.cursor} $digest")
            }
            val accepted = step("replacement progress") { imports.progress(importId)!! }
            assertEquals(ConfigImportPhase.OPERATIONS_ACCEPTED, accepted.phase)
            assertEquals(accepted.total, accepted.accepted)
            assertTrue(current { db.syncOutboxDao().getAll().isEmpty() })
            val replaced = current { db.habitDao().getAllHabitsOnce() }
            assertEquals(3, replaced.size); assertTrue(replaced.none { it.uuid in originalIds })
            assertTrue(current { db.completionDao().getAllCompletionsOnce().isEmpty() })
            assertEquals(0, current { db.metricLogDao().countAll() })
            val importedOnce = replaced.single { it.completionPolicy == "one_and_done" }
            assertFalse(current { habits.getOneTimeStatus(importedOnce.id).completed })
            assertEquals(oldPackSelection, icons.library(context).selection)
            assertEquals(themeBefore, themes.current().saved)
            assertEquals(mappedTheme.definition, themes.export(requireNotNull(installedTheme)).definition)
            val snapshot = requireNotNull(http.session(requireNotNull(tokens.localSyncAccess())) { it.roundBootstrap() })
            assertEquals(replaced.map { it.uuid }.toSet(), snapshot.changes.filter { it.entityType == "plan_node" }.map { it.entityUuid }.toSet())
            assertTrue(snapshot.changes.none { it.entityType in setOf("activity_event", "metric_observation") })
            val nextExport = step("replaced configuration export") { exports.publish(exports.prepare()) { it } }
            assertEquals(source.manifest.nodes.map { it.name }.toSet(), nextExport.manifest.nodes.map { it.name }.toSet())
            val importedAsset = (nextExport.manifest.metrics.single().appearance.icon as IconReference.Asset).assetId
            assertTrue(importedAsset !in oldAssets)
            assertArrayEquals(png, nextExport.readBlob(nextExport.manifest.iconPack!!.assets.single { it.assetId == importedAsset }.light.sha256))
            assertEquals(receipt, step("replacement exact replay") { imports.resume(importId, source, context) })
            assertEquals(Result.success(), step("replacement repeated business sync", 90_000) { businessWorker() })
            assertEquals(replaced, current { db.habitDao().getAllHabitsOnce() })
            assertEquals(accepted, current { imports.progress(importId) })
        }

        internal fun exportedBytes() = source.exportBytes()

        internal suspend fun reopenExport(bytes: ByteArray) {
            assertArrayEquals(source.exportBytes(), bytes)
            source = ValidatedConfigBundle.parse(bytes)
        }

        internal suspend fun checkWireEvidence(stage: Int, publishedDigest: String?): ConfigStageEvidence = current {
            if (publishedDigest != null) assertEquals(publishedDigest, hash(exportedBytes()))
            sessions.exclusive {
                val access = requireNotNull(tokens.localSyncAccess())
                val installation = requireNotNull(tokens.registeredInstallationId())
                val proof = db.withTransaction {
                    val sql = db.openHelper.writableDatabase
                    val expected = when (stage) { 1 -> 5; 2 -> 8; 3, 4 -> 18; else -> error("Unknown stage") }
                    val evidence = listOf("next_request_origins", "next_transmissions", "next_acceptances").associateWith { table ->
                        sql.query("SELECT kind,requestId FROM $table ORDER BY kind,requestId").use { rows ->
                            buildMap {
                                while (rows.moveToNext()) {
                                    val kind = rows.getString(0)
                                    val request = rows.getString(1)
                                    require(kind == NEXT_OPERATION && isContractUuid(request))
                                    put(request, requireNotNull(NextRequestSql.rowHash(sql, table,
                                        "kind=? AND requestId=?", arrayOf(kind, request))))
                                }
                            }
                        }
                    }
                    assertEquals(expected, evidence.getValue("next_request_origins").size)
                    val accepted = evidence.getValue("next_acceptances").keys
                    assertEquals(if (stage == 3) 8 else expected, accepted.size)
                    val transmitted = evidence.getValue("next_transmissions").keys
                    assertTrue(evidence.getValue("next_request_origins").keys.containsAll(transmitted))
                    assertTrue(transmitted.containsAll(accepted))
                    if (stage != 3) assertEquals(accepted, transmitted)
                    if (stage >= 3) {
                        val assigned = NextConfigImportStore(db).network(importId).plan.steps.map { it.operationId }.toSet()
                        assertEquals(10, assigned.size)
                        assertTrue(evidence.getValue("next_request_origins").keys.containsAll(assigned))
                        assertEquals(8, (accepted - assigned).size)
                        assertEquals(if (stage == 3) emptySet() else assigned, accepted.intersect(assigned))
                    }
                    evidence
                }
                check(tokens.isCurrentSyncAuthority(access) && tokens.registeredInstallationId() == installation)
                ConfigStageEvidence(db, access, installation, proof)
            }
        }
    }
}

private data class ConfigWorkerCursor(val room: HabitDatabase, val access: LocalSyncAccess, val installation: String,
    val generation: Long, val cursor: Long, val accepted: Set<String>)

internal data class ConfigStageEvidence(val room: HabitDatabase, val authority: LocalSyncAccess,
    val installation: String, val rows: Map<String, Map<String, String>>)
