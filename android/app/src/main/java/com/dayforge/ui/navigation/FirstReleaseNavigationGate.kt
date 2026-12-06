package com.dayforge.ui.navigation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.dayforge.R
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import com.dayforge.data.local.LocalSyncAccess
import com.dayforge.data.local.PreferencesManager
import com.dayforge.data.local.TokenManager
import com.dayforge.domain.service.SyncManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/** A saved NavController can restore a private detail regardless of the graph's start destination. */
@Composable
internal fun FirstReleaseNavigationGate(
    load: suspend () -> LocalSyncAccess?,
    login: @Composable (() -> Unit) -> Unit,
    business: @Composable () -> Unit
) {
    val navigationStates = rememberSaveableStateHolder()
    var check by remember { mutableIntStateOf(0) }
    var checking by remember { mutableStateOf(true) }
    var source by remember { mutableStateOf<LocalSyncAccess?>(null) }
    LaunchedEffect(check) {
        source = try { load() } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) { null }
        checking = false
    }
    if (checking) {
        val description = stringResource(R.string.session_preparation_checking)
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.semantics { contentDescription = description })
        }
        return
    }
    val verified = source
    if (verified == null) {
        login { checking = true; check++ }
    } else {
        // The same installed offline login can restore position. A different login, device or
        // replica has a distinct saveable state namespace even if numeric detail IDs coincide.
        val identity = listOf(verified.session.authentication.userId, verified.session.authentication.generation,
            verified.session.serverInstanceId, verified.session.syncEpoch, verified.deviceId).joinToString("/")
        navigationStates.SaveableStateProvider(identity) { business() }
    }
}

internal suspend fun verifiedNavigationSource(tokens: TokenManager, preferences: PreferencesManager, sync: SyncManager): LocalSyncAccess? {
    val server = preferences.trustedServer.first() ?: return null
    val access = tokens.localSyncAccess() ?: return null
    if (access.deviceId == null || access.session.serverInstanceId != server.serverId) return null
    return access.takeIf { sync.firstReleaseReplicaReady(it.session.authentication) && tokens.isCurrentSyncAuthority(it) }
}
