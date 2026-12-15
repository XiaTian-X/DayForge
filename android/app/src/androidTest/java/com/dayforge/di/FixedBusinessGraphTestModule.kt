package com.dayforge.di

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.dayforge.data.local.HabitDatabase
import com.dayforge.data.local.HabitDatabaseProvider
import com.dayforge.data.local.PreferencesManager
import com.dayforge.data.local.TokenManager
import com.dayforge.data.local.TokenCipher
import com.dayforge.data.local.dao.CompletionDao
import com.dayforge.data.local.dao.HabitDao
import com.dayforge.data.local.dao.HabitMetricLinkDao
import com.dayforge.data.local.dao.MetricDao
import com.dayforge.data.local.dao.MetricLogDao
import com.dayforge.data.local.dao.TimeLogDao
import com.dayforge.data.local.dao.SyncConflictDao
import com.dayforge.data.local.dao.SyncOutboxDao
import com.dayforge.domain.service.StructuralEditGuard
import com.dayforge.data.repository.SyncProblemRepository
import com.dayforge.data.repository.SyncV2Merger
import com.dayforge.domain.service.ConfigImportService
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/** Original raw bindings are test-only fixed-graph fixtures. Production assembly/lint must
 * compile without this module. These tests do not prove automatic Host graph replacement;
 * new physical Host tests deliberately do not request any of these bindings.
 */
@Module
@InstallIn(SingletonComponent::class)
object FixedBusinessGraphTestModule {
    @Provides
    @Singleton
    fun provideHabitDatabase(@ApplicationContext context: Context): HabitDatabase {
            return HabitDatabaseProvider.getInstance(context)
        }

    @Provides
    @Singleton
    fun provideHabitDao(database: HabitDatabase): HabitDao {
            return database.habitDao()
        }

    @Provides
    @Singleton
    fun provideCompletionDao(database: HabitDatabase): CompletionDao {
            return database.completionDao()
        }

    @Provides
    @Singleton
    fun provideTimeLogDao(database: HabitDatabase): TimeLogDao {
            return database.timeLogDao()
        }

    @Provides
    @Singleton
    fun provideMetricDao(database: HabitDatabase): MetricDao {
            return database.metricDao()
        }

    @Provides
    @Singleton
    fun provideMetricLogDao(database: HabitDatabase): MetricLogDao {
            return database.metricLogDao()
        }

    @Provides
    @Singleton
    fun provideHabitMetricLinkDao(database: HabitDatabase): HabitMetricLinkDao {
            return database.habitMetricLinkDao()
        }

    @Provides
    @Singleton
    fun provideSyncOutboxDao(database: HabitDatabase): SyncOutboxDao {
            return database.syncOutboxDao()
        }

    @Provides
    @Singleton
    fun provideSyncConflictDao(database: HabitDatabase): SyncConflictDao {
            return database.syncConflictDao()
        }

    @Provides
    @Singleton
    fun provideSyncV2Merger(
            database: HabitDatabase,
            habitDao: HabitDao,
            completionDao: CompletionDao,
            timeLogDao: TimeLogDao,
            metricDao: MetricDao,
            metricLogDao: MetricLogDao,
            habitMetricLinkDao: HabitMetricLinkDao,
            outboxDao: SyncOutboxDao,
            conflictDao: SyncConflictDao
        ): SyncV2Merger = SyncV2Merger(
            database,
            habitDao,
            completionDao,
            timeLogDao,
            metricDao,
            metricLogDao,
            habitMetricLinkDao,
            outboxDao,
            conflictDao
        )

    @Provides
    @Singleton
    fun provideSyncProblemRepository(
        tokens: TokenManager, preferences: PreferencesManager, habits: HabitDao, completions: CompletionDao,
        timers: TimeLogDao, metrics: MetricDao, outbox: SyncOutboxDao, conflicts: SyncConflictDao,
        merger: SyncV2Merger,
        sessions: com.dayforge.domain.service.AccountSessionCoordinator, database: HabitDatabase
    ): SyncProblemRepository = SyncProblemRepository(tokens, preferences, habits, completions, timers,
        metrics, outbox, conflicts, merger, sessions, database)

    @Provides
    @Singleton
    fun provideConfigImportService(
            habitDao: HabitDao,
            metricDao: MetricDao,
            habitMetricLinkDao: HabitMetricLinkDao,
            database: HabitDatabase,
            structuralEditGuard: StructuralEditGuard
        ): ConfigImportService {
            return ConfigImportService(
                habitDao,
                metricDao,
                habitMetricLinkDao,
                database,
                structuralEditGuard
            )
        }
}
