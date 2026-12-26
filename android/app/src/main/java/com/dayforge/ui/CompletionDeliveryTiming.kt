package com.dayforge.ui

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * A physical test can independently release two page inputs at these coroutine boundaries.
 * No production binding. The observer sees order and membership, never a claim or receipt.
 */
internal fun interface CompletionDeliveryTiming {
    enum class Stage { BEFORE_SOURCE, ADMITTED, BEFORE_PUBLICATION }

    data class Admission(val correctCard: Boolean, val registered: Boolean, val currentPublication: Boolean,
        val foreground: Boolean)

    suspend fun await(order: Long, stage: Stage, read: ((String) -> Admission)?)
    suspend fun await(order: Long, stage: Stage) = await(order, stage, null)
}

@Module
@InstallIn(SingletonComponent::class)
internal interface CompletionDeliveryModule {
    @BindsOptionalOf fun timing(): CompletionDeliveryTiming
}
