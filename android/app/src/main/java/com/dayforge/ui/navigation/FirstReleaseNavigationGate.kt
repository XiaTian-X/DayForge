package com.dayforge.ui.navigation

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.dayforge.R
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import com.dayforge.data.local.LocalSyncAccess
import com.dayforge.data.local.PreferencesManager
import com.dayforge.data.local.TokenManager
import com.dayforge.domain.service.SyncManager
import com.dayforge.ui.screens.recovery.LocalReplicaRecoveryEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first

private sealed interface NavigationCheck {
    data object Checking : NavigationCheck
    data object ReadFailed : NavigationCheck
    data object Login : NavigationCheck
    data class Ready(val access: LocalSyncAccess) : NavigationCheck
}

/** A saved NavController can restore a private detail regardless of the graph's start destination. */
@Composable
internal fun FirstReleaseNavigationGate(
    load: suspend () -> LocalSyncAccess?,
    login: @Composable (() -> Unit) -> Unit,
    business: @Composable () -> Unit
) {
    val navigationStates = rememberSaveableStateHolder()
    var state by remember { mutableStateOf<NavigationCheck>(NavigationCheck.Checking) }
    when (val result = state) {
        NavigationCheck.Checking -> {
            LaunchedEffect(Unit) {
                val checked = try {
                    load()?.let { NavigationCheck.Ready(it) } ?: NavigationCheck.Login
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    NavigationCheck.ReadFailed
                }
                currentCoroutineContext().ensureActive()
                state = checked
            }
            val description = stringResource(R.string.session_preparation_checking)
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.semantics { contentDescription = description })
            }
        }
        NavigationCheck.ReadFailed -> {
            val recovery = LocalReplicaRecoveryEntry.current
            Surface(Modifier.fillMaxSize()) {
                Column(
                    Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)
                ) {
                    Text(stringResource(R.string.navigation_local_check_failed))
                    Button(onClick = { state = NavigationCheck.Checking }) {
                        Text(stringResource(R.string.replica_display_retry))
                    }
                    TextButton(onClick = { state = NavigationCheck.Login }) {
                        Text(stringResource(R.string.login_title))
                    }
                    if (recovery != null) {
                        TextButton(onClick = recovery) { Text(stringResource(R.string.replica_recovery_title)) }
                    }
                }
            }
        }
        NavigationCheck.Login -> login { state = NavigationCheck.Checking }
        is NavigationCheck.Ready -> {
            // Only this authenticated offline login may restore its saved navigation position.
            val access = result.access
            val identity = listOf(access.session.authentication.userId, access.session.authentication.generation,
                access.session.serverInstanceId, access.session.syncEpoch, access.deviceId).joinToString("/")
            navigationStates.SaveableStateProvider(identity) { business() }
        }
    }
}

internal suspend fun verifiedNavigationSource(tokens: TokenManager, preferences: PreferencesManager, sync: SyncManager): LocalSyncAccess? {
    val server = preferences.trustedServer.first() ?: return null
    val access = tokens.localSyncAccess() ?: return null
    if (access.deviceId == null || access.session.serverInstanceId != server.serverId) return null
    return access.takeIf { sync.firstReleaseReplicaReady(it.session.authentication) && tokens.isCurrentSyncAuthority(it) }
}
