@file:kotlinx.serialization.UseSerializers(
    com.dayforge.domain.model.ContractStringSerializer::class, com.dayforge.domain.model.ContractIntegerSerializer::class,
    com.dayforge.domain.model.ContractLongSerializer::class, com.dayforge.domain.model.ContractBooleanSerializer::class
)

package com.dayforge.data.appearance

import androidx.room.Entity
import com.dayforge.domain.model.AssetSyncContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal data class AccountPackDefault(
    val context: AssetSyncContext, val version: Long, val pack: IconPackVersion?,
    @SerialName("is_primary_editor") val primaryEditor: Boolean
) {
    init { require(version >= 0 && (version > 0 || pack == null)) }
}

@Serializable
internal data class AccountPackChange(
    val context: AssetSyncContext, @SerialName("expected_version") val expectedVersion: Long,
    val pack: IconPackVersion?
) {
    init { require(expectedVersion in 0 until Long.MAX_VALUE) }
}

internal val AccountIconContext.binding get() =
    AssetSyncContext(namespace.serverInstanceId, namespace.syncEpoch, access.deviceId)

/** Durable local policy. The selected pack in icon_pack_selection is always the last fully verified one. */
@Serializable
internal data class AccountPackPreference(
    val following: Boolean, val remote: AccountPackDefault? = null, val capabilityRevision: Int? = null,
    val pending: AccountPackChange? = null, val conflict: Boolean = false, val capabilityPresent: Boolean = true
) {
    init {
        require((remote == null) == (capabilityRevision == null))
        require(capabilityRevision == null || capabilityRevision >= 0)
        require(pending == null || (remote != null && remote.primaryEditor && !conflict &&
            pending.context == remote.context && pending.expectedVersion == remote.version))
    }

    fun supported(context: AccountIconContext): Boolean = capabilityPresent &&
        remote?.context == context.binding && capabilityRevision == context.access.capabilityRevision

    fun canPublish(context: AccountIconContext): Boolean =
        supported(context) && context.access.canDeclare && remote?.primaryEditor == true

    fun observe(context: AccountIconContext, reply: AccountPackDefault): AccountPackPreference {
        require(reply.context == context.binding)
        require(remote == null || reply.version > remote.version ||
            (reply.version == remote.version && reply.pack == remote.pack)) { "ICON_DEFAULT_VERSION_CHANGED" }
        val received = pending != null && reply.version == pending.expectedVersion + 1 && reply.pack == pending.pack
        val rejected = pending != null && !received && (pending.context != reply.context || !reply.primaryEditor ||
            !context.access.canDeclare || capabilityRevision != context.access.capabilityRevision || reply.version != pending.expectedVersion)
        return copy(remote = reply, capabilityRevision = context.access.capabilityRevision, capabilityPresent = true,
            following = following && !rejected, pending = if (received || rejected) null else pending,
            conflict = rejected || conflict)
    }

    fun validatedFor(namespace: AccountIconNamespace): AccountPackPreference = apply {
        require(remote == null || (remote.context.serverInstanceId == namespace.serverInstanceId &&
            remote.context.syncEpoch == namespace.syncEpoch)) { "ICON_DEFAULT_SCOPE_CHANGED" }
    }

    fun encode(): String = format.encodeToString(serializer(), this)

    companion object {
        private val format = Json { encodeDefaults = true }
        fun decode(value: String, namespace: AccountIconNamespace): AccountPackPreference {
            require(value.length in 1..4096)
            val result = format.decodeFromString(serializer(), value).validatedFor(namespace)
            require(result.encode() == value) { "ICON_DEFAULT_STATE_INVALID" }
            return result
        }
    }
}

@Entity(tableName = "icon_pack_preferences", primaryKeys = ["accountId", "serverInstanceId", "syncEpoch"])
internal data class AccountPackPreferenceRow(val accountId: String, val serverInstanceId: String,
    val syncEpoch: String, val contents: String)

internal sealed interface IconSelectionAction {
    data object Local : IconSelectionAction
    data class Publish(val expectedVersion: Long) : IconSelectionAction
    data class Follow(val observed: AccountPackPreference) : IconSelectionAction
    data class ApplyDefault(val observed: AccountPackPreference) : IconSelectionAction
    data object Restore : IconSelectionAction
}
