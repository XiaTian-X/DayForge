package com.dayforge.data.repository

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.core.app.ApplicationProvider
import com.dayforge.data.local.AndroidKeystoreTokenCipher
import com.dayforge.data.local.HabitDatabase
import com.dayforge.data.local.HabitDatabaseProvider
import com.dayforge.data.local.PreferencesManager
import com.dayforge.data.local.TokenManager
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.model.HabitSchedule
import com.dayforge.data.model.HabitType
import com.dayforge.domain.service.AccountSessionCoordinator
import java.io.File
import java.security.KeyStore
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Before

/** Real on-disk Room, DataStore and Keystore for historical-storage and recovery tests. */
abstract class SyncPersistenceFixture {
    private val context: Context = ApplicationProvider.getApplicationContext()
    protected val json = Json { ignoreUnknownKeys = true }
    private val alias = "dayforge.test.sync.${UUID.randomUUID()}"
    private val files = listOf("tokens", "preferences").map {
        File(context.cacheDir, "sync-$it-${UUID.randomUUID()}.preferences_pb")
    }
    private val scopes = mutableListOf<CoroutineScope>()
    protected open val nativeFactory: SupportSQLiteOpenHelper.Factory? = null
    protected lateinit var database: HabitDatabase
    protected lateinit var tokenStore: DataStore<Preferences>
    protected lateinit var tokens: TokenManager
    protected lateinit var repository: SyncProblemRepository
    protected lateinit var merger: SyncV2Merger

    @Before fun setup() = runBlocking {
        check(context.packageName == "com.dayforge.testbed")
        HabitDatabaseProvider.clearInstanceForTesting()
        context.deleteDatabase("habit_database")
        openStores()
        tokens.saveTokens("synthetic-access", "synthetic-refresh", "member", "account-a", false)
        tokens.prepareSyncAccount("account-a")
        tokens.saveServerIdentity("server-a", "epoch-a")
        tokens.saveSyncCursor(0)
    }

    private fun openStores() {
        database = nativeFactory?.let {
            HabitDatabaseProvider.build(context, nativeFactory = it).also(HabitDatabaseProvider::setInstanceForTesting)
        } ?: HabitDatabaseProvider.getInstance(context)
        val stores = files.map { file ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            scopes += scope
            PreferenceDataStoreFactory.create(scope = scope, produceFile = { file })
        }
        tokenStore = stores[0]
        tokens = TokenManager(tokenStore, AndroidKeystoreTokenCipher(alias))
        val preferences = PreferencesManager(stores[1])
        merger = SyncV2Merger(database, database.habitDao(), database.completionDao(),
            database.timeLogDao(), database.metricDao(), database.metricLogDao(),
            database.habitMetricLinkDao(), database.syncOutboxDao(), database.syncConflictDao())
        repository = SyncProblemRepository(tokens, preferences, database.habitDao(), database.completionDao(),
            database.timeLogDao(), database.metricDao(), database.syncOutboxDao(), database.syncConflictDao(),
            merger, AccountSessionCoordinator(), database)
    }

    private suspend fun closeStores() {
        scopes.forEach { it.coroutineContext[Job]!!.cancelAndJoin() }
        scopes.clear()
        if (::database.isInitialized) database.close()
        HabitDatabaseProvider.clearInstanceForTesting()
    }

    protected suspend fun reopen() {
        closeStores()
        openStores()
    }

    @After fun cleanup() = runBlocking {
        closeStores()
        if (context.packageName == "com.dayforge.testbed") context.deleteDatabase("habit_database")
        files.forEach { it.delete() }
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(alias) }
        Unit
    }

    protected suspend fun insertGoal(title: String): HabitEntity {
        val entity = HabitEntity(name = title, habitType = HabitType.GOAL,
            iconResId = 1, colorHex = "#123456", schedule = HabitSchedule.Daily)
        return entity.copy(id = database.habitDao().insert(entity))
    }

}
