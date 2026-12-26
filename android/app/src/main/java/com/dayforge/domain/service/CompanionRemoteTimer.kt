package com.dayforge.domain.service

import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.data.local.DatabaseRuntimeHost
import com.dayforge.data.repository.CompanionTimerProof
import com.dayforge.domain.model.TimerActionAuthority
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/** A revoked observation must never follow the same local id into a replacement graph. */
internal fun observeCompanionRemoteEnd(host: DatabaseRuntimeHost?, original: DatabaseObjectSelection,
    source: TimerActionAuthority): Flow<CompanionTimerProof> {
    val publication = original.publication
    if (host == null || original.kind != DatabaseObjectSelection.Kind.HABIT || original.uuid != source.habitUuid ||
        !publication.belongsTo(host) || !publication.isCurrentInMemory()) return flowOf(CompanionTimerProof.PENDING)
    return host.observe { graph ->
        if (publication.isCurrentInMemory()) graph.timerHistoryReader.observeCompanionRemoteEnd(original.id, source)
        else flowOf(CompanionTimerProof.PENDING)
    }.map {
        if (publication.isCurrentInMemory() && it.publication.isCurrentInMemory()) it.value
        else CompanionTimerProof.PENDING
    }
}
