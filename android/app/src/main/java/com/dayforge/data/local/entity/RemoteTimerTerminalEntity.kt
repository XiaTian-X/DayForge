package com.dayforge.data.local.entity

import androidx.room.Entity
import androidx.room.Index
import kotlinx.serialization.Serializable

/** Independent remote completion witness; the local device never issues the peer's stop receipt. */
@Serializable
internal data class RemoteTimerTerminalEntity(
    val sessionUuid: String,
    val accountId: String,
    val serverInstanceId: String,
    val syncEpoch: String,
    val deviceId: String,
    val installationId: String,
    val habitUuid: String,
    val roundUuid: String,
    val originalProofJson: String,
    val statusJson: String,
    val eventJson: String,
    val prefixJson: String,
    val evidenceHash: String = ""
)

/** A row fits Android's CursorWindow even for long original command histories. No cascading foreign key. */
@Entity(tableName = "remote_timer_terminals", primaryKeys = ["sessionUuid", "part"], indices = [Index("habitUuid")])
data class RemoteTimerTerminalChunk(
    val sessionUuid: String,
    val part: Int,
    val habitUuid: String,
    val parts: Int,
    val totalBytes: Int,
    val evidenceHash: String,
    val payload: ByteArray
)
