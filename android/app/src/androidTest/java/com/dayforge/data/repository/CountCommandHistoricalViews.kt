package com.dayforge.data.repository

/** Both real, exact projection edges must accept their input. A nonempty STOP table cannot
 * accidentally turn an invalid v19 negative case into a passing null result. */
internal fun projectCountFixtureToV19(current: ReplicaStorageProof): ReplicaStorageProof? =
    NextReplicaV19StorageView.project(requireNotNull(NextReplicaV20StorageView.project(current)))
