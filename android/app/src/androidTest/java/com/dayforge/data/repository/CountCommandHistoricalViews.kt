package com.dayforge.data.repository

import kotlinx.serialization.json.JsonPrimitive

/** Preserve the complete input of each historical edge before exercising its original refusal. */
internal fun projectCountFixtureToV20(current: ReplicaStorageProof): ReplicaStorageProof? {
    val v21 = if (current.contents.getValue("user_version") == JsonPrimitive(22))
        NextReplicaV21StorageView.project(current) ?: return null else current
    return NextReplicaV20StorageView.project(v21)
}

internal fun projectCountFixtureToV19(current: ReplicaStorageProof): ReplicaStorageProof? =
    NextReplicaV19StorageView.project(requireNotNull(projectCountFixtureToV20(current)))
