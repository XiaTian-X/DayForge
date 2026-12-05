package com.dayforge.ui.screens.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.testTag
import com.dayforge.R
import androidx.hilt.navigation.compose.hiltViewModel
import com.dayforge.data.model.SyncProgress
import com.dayforge.data.local.entity.SyncOutboxEntity
import com.dayforge.data.local.entity.SyncConflictEntity
import com.dayforge.data.local.entity.TimerCommandEntity
import com.dayforge.ui.screens.recovery.LocalReplicaRecoveryEntry
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Settings screen with sync status, manual sync trigger, and account management.
 */
private class RejectedChangeConfirmation(val frame: com.dayforge.data.model.SyncProblemFrame?,
    val row: SyncOutboxEntity, val session: com.dayforge.data.local.LocalDataSession?)
private class RejectedTimerConfirmation(val frame: com.dayforge.data.model.SyncProblemFrame?,
    val row: TimerCommandEntity, val session: com.dayforge.data.local.LocalDataSession?)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel = hiltViewModel(),
    onNavigateBack: () -> Unit,
    onNavigateToLogin: () -> Unit = {},
    onNavigateToPermission: () -> Unit = {},
    onNavigateToAdmin: () -> Unit = {},
    onNavigateToToken: () -> Unit = {},
    modifier: Modifier = Modifier,
    onNavigateToIcons: () -> Unit = {},
    onNavigateToCompanion: () -> Unit = {}
) {
    val openReplicaRecovery = LocalReplicaRecoveryEntry.current
    val syncProgress by viewModel.syncProgress.collectAsState()
    val isOnline by viewModel.isOnline.collectAsState()
    val lastSyncTime by viewModel.lastSyncTime.collectAsState()
    val activeServerUrl by viewModel.activeServerUrl.collectAsState()
    val isLoggedIn by viewModel.isLoggedIn.collectAsState()
    val isAdmin by viewModel.isAdmin.collectAsState()
    val canEditStructure by viewModel.canEditStructure.collectAsState()
    val isPrimaryEditor by viewModel.isPrimaryEditor.collectAsState()
    val userEmail by viewModel.userEmail.collectAsState()
    val showSyncError by viewModel.showSyncError.collectAsState()
    val syncErrorMessage by viewModel.syncErrorMessage.collectAsState()
    val isLoggingOut by viewModel.isLoggingOut.collectAsState()
    val actionBusy by viewModel.actionBusy.collectAsState()
    val manualSyncPending by viewModel.manualSyncPending.collectAsState()
    val showActiveTimerDialog by viewModel.showActiveTimerDialog.collectAsState()
    val activeTimerHabitName by viewModel.activeTimerHabitName.collectAsState()
    val activeTimerDuration by viewModel.activeTimerDuration.collectAsState()
    val observedProblems by viewModel.syncProblems.collectAsState()
    val problemHolder = viewModel.syncProblemFrame.collectAsState()
    val problemFrame = problemHolder.value
    val syncProblems = if (!viewModel.usesProblemSource) observedProblems else problemFrame?.value ?: when (observedProblems) {
        com.dayforge.data.model.SyncProblems.Unavailable -> com.dayforge.data.model.SyncProblems.Unavailable
        else -> com.dayforge.data.model.SyncProblems.Checking
    }
    val recoveryHolder = viewModel.recoveryFrames.collectAsState()
    val recoveryFrame = recoveryHolder.value
    val recoveryState = recoveryFrame.value
    val legacyProblems = syncProblems as? com.dayforge.data.model.SyncProblems.Legacy
    val rejectedChanges = legacyProblems?.changes.orEmpty()
    val syncConflicts = legacyProblems?.conflicts.orEmpty()
    val rejectedTimerCommands = legacyProblems?.timers.orEmpty()
    var showRejectedChanges by remember { mutableStateOf(false) }
    var rejectedChangeToDiscard by remember { mutableStateOf<RejectedChangeConfirmation?>(null) }
    var rejectedTimerToCancel by remember { mutableStateOf<RejectedTimerConfirmation?>(null) }

    // Capture immutable frames in this composition. Stored callbacks must never consult a
    // delegated State getter later and adopt another picker/preview/account request.
    val legacyConfigHolder = viewModel.legacyConfigFrame.collectAsState()
    val legacyConfigFrame = legacyConfigHolder.value
    val exportProgress = legacyConfigFrame.exportProgress
    val exportResult = legacyConfigFrame.exportResult
    val importProgress = legacyConfigFrame.importProgress
    val importConfirmData = legacyConfigFrame.confirm
    val importResult = legacyConfigFrame.importResult
    val configFileHolder = viewModel.configFileState.collectAsState()
    val configFileState = configFileHolder.value

    var showLogoutDialog by remember { mutableStateOf(false) }

    // Get context for file operations
    val context = LocalContext.current

    // Coroutine scope for file operations
    val coroutineScope = rememberCoroutineScope()

    // Language selection state
    val languageCode by viewModel.languageCode.collectAsState()
    var showLanguageDialog by remember { mutableStateOf(false) }

    // Theme selection state
    val themeState by viewModel.themeState.collectAsState()
    val selectedTheme = (themeState as? com.dayforge.data.appearance.DeviceThemeLoadState.Ready)?.theme?.saved?.selection
    val themeMode = when (selectedTheme?.mode) {
        com.dayforge.domain.appearance.DeviceThemeMode.LIGHT -> "light"
        com.dayforge.domain.appearance.DeviceThemeMode.DARK -> "dark"
        else -> null
    }
    var showThemeDialog by remember { mutableStateOf(false) }

    // Global color theme state
    val lightColorThemeId = selectedTheme?.light?.choiceKey().orEmpty()
    val darkColorThemeId = selectedTheme?.dark?.choiceKey().orEmpty()
    var showLightThemeDialog by remember { mutableStateOf(false) }
    var showDarkThemeDialog by remember { mutableStateOf(false) }

    // Card color style state
    val cardColorStyle = if (selectedTheme?.cardStyle == com.dayforge.domain.appearance.DeviceCardStyle.PERSONALIZED)
        "personalized" else "follow_theme"
    var showCardColorStyleDialog by remember { mutableStateOf(false) }

    // Global notifications enabled state (NOTIFY-04)
    val legacyCompanion = viewModel.legacyCompanionSession.collectAsState().value
    val countCompanionEnabled by viewModel.countCompanionEnabled.collectAsState(initial = false)
    val globalNotificationsEnabled by viewModel.globalNotificationsEnabled.collectAsState()

    // Theme import/export state
    val themeImportProgress by viewModel.themeImportProgress.collectAsState()
    val themeImportResult by viewModel.themeImportResult.collectAsState()
    val themeExportProgress by viewModel.themeExportProgress.collectAsState()
    val themeExportResult by viewModel.themeExportResult.collectAsState()
    val themeDeleteResult by viewModel.themeDeleteResult.collectAsState()

    val choices by viewModel.themeChoices.collectAsState()
    val allLightThemes = choices.filter { it.suitableForLight }
    val allDarkThemes = choices.filter { it.suitableForDark }
    val themePreview by viewModel.themePreview.collectAsState()
    val themeActionError by viewModel.themeActionError.collectAsState()
    val themeEditor by viewModel.themeEditorState.collectAsState()

    // Theme delete confirmation state
    var themeToDelete by remember { mutableStateOf<ThemeChoiceSummary?>(null) }

    // Theme export option state
    var themeExportOptions by remember { mutableStateOf<ThemeChoiceSummary?>(null) }

    // Determine current effective mode
    val isSystemInDarkTheme = isSystemInDarkTheme()
    val effectiveDarkMode = when (themeMode) {
        "light" -> false
        "dark" -> true
        null -> isSystemInDarkTheme  // System default
        else -> isSystemInDarkTheme
    }

    var legacyImportTicket by remember { mutableStateOf<SettingsLegacyPicker?>(null) }
    var legacyExportTicket by remember { mutableStateOf<SettingsLegacyPicker?>(null) }
    var nextImportTicket by remember { mutableStateOf<ConfigFilePicker?>(null) }
    var nextExportTicket by remember { mutableStateOf<ConfigFilePicker?>(null) }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val original = legacyImportTicket; legacyImportTicket = null
        viewModel.readLegacyImportFrom(original, uri)
    }
    val configExportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val original = legacyExportTicket; legacyExportTicket = null
        viewModel.writeLegacyExportFrom(original, uri)
    }
    val configV2ImportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val original = nextImportTicket; nextImportTicket = null
        viewModel.readConfigImportFrom(original, uri)
    }
    val configV2ExportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val original = nextExportTicket; nextExportTicket = null
        viewModel.writeConfigExportFrom(original, uri)
    }
    val launchConfigImport: (Boolean) -> Unit = { recover -> coroutineScope.launch {
        if (nextImportTicket != null) return@launch
        var accepted: ConfigFilePicker? = null
        try {
            accepted = viewModel.beginConfigImportFrom(configFileState, recover)
            if (accepted != null) {
                nextImportTicket = accepted
                configV2ImportLauncher.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
            }
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            if (nextImportTicket === accepted) nextImportTicket = null
            viewModel.configPickerFailedFrom(accepted)
        }
    } }
    val launchConfigExport = { coroutineScope.launch {
        if (nextExportTicket != null) return@launch
        var accepted: ConfigFilePicker? = null
        try {
            accepted = viewModel.beginConfigExportFrom(configFileState)
            if (accepted != null) {
                nextExportTicket = accepted
                configV2ExportLauncher.launch("dayforge-config-${java.time.LocalDate.now()}.zip")
            }
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            if (nextExportTicket === accepted) nextExportTicket = null
            viewModel.configPickerFailedFrom(accepted)
        }
    } }
    val launchLegacyImport = { coroutineScope.launch {
        if (legacyImportTicket != null) return@launch
        var accepted: SettingsLegacyPicker? = null
        try {
            accepted = viewModel.beginLegacyPickerFrom(configFileState, false)
            if (accepted != null) { legacyImportTicket = accepted; importLauncher.launch(arrayOf("application/json")) }
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            if (legacyImportTicket === accepted) legacyImportTicket = null
            viewModel.legacyPickerFailedFrom(accepted)
        }
    } }
    val launchLegacyExport = { coroutineScope.launch {
        if (legacyExportTicket != null) return@launch
        var accepted: SettingsLegacyPicker? = null
        try {
            accepted = viewModel.beginLegacyPickerFrom(configFileState, true)
            if (accepted != null) {
                legacyExportTicket = accepted
                val dateFormat = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault())
                configExportLauncher.launch("habits-config-${dateFormat.format(java.util.Date())}.json")
            }
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            if (legacyExportTicket === accepted) legacyExportTicket = null
            viewModel.legacyPickerFailedFrom(accepted)
        }
    } }

    // File picker for theme import
    val themeImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.importTheme(uri)
        }
    }
    val launchThemeImport = {
        try { themeImportLauncher.launch(arrayOf("application/json")) }
        catch (error: Exception) { viewModel.themeImportPickerFailed(error) }
    }

    // File saver for theme export
    val themeExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        viewModel.writeThemeExport(uri)
    }

    // Sync progress dialog
    val showSyncProgressDialog = syncProgress.let { progress ->
        progress.isRunning()
    }

    LaunchedEffect(syncProblems) {
        if (syncProblems.count == 0) showRejectedChanges = false
        rejectedChangeToDiscard?.let { original ->
            if (legacyProblems == null || legacyProblems.session != original.session ||
                original.frame?.isCurrent() == false || original.row !in legacyProblems.changes) rejectedChangeToDiscard = null
        }
        rejectedTimerToCancel?.let { original ->
            if (legacyProblems == null || legacyProblems.session != original.session ||
                original.frame?.isCurrent() == false || original.row !in legacyProblems.timers) rejectedTimerToCancel = null
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                actions = { com.dayforge.ui.companion.QuietCompanion() },
                title = { Text(stringResource(R.string.settings_title)) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.content_description_back))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    titleContentColor = MaterialTheme.colorScheme.onPrimary,
                    navigationIconContentColor = MaterialTheme.colorScheme.onPrimary
                )
            )
        },
        modifier = modifier
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .testTag("settings-list"),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Sync Status Section
            item {
                Text(
                    text = stringResource(R.string.settings_sync_section),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(vertical = 8.dp)
                )
            }

            item {
                SyncStatusCard(
                    actionBusy = actionBusy || isLoggingOut || manualSyncPending,
                    isOnline = isOnline,
                    isLoggedIn = isLoggedIn,
                    lastSyncTime = viewModel.formatLastSyncTime(lastSyncTime),
                    activeServerUrl = activeServerUrl,
                    syncProgress = syncProgress,
                    canEditStructure = canEditStructure,
                    isPrimaryEditor = isPrimaryEditor,
                    rejectedCount = syncProblems.count,
                    onRejectedClick = { showRejectedChanges = true },
                    onSyncClick = { viewModel.sync() },
                    onMakePrimaryClick = { viewModel.makeCurrentDevicePrimary() }
                )
            }

            // Credential-free local profile hint, independent of the authenticated problem scan.
            if (openReplicaRecovery != null) item {
                TextButton(openReplicaRecovery, modifier = Modifier.testTag("settings-replica-recovery")) {
                    Text(stringResource(R.string.replica_recovery_title))
                }
            }

            // Divider
            item {
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 16.dp),
                    color = MaterialTheme.colorScheme.outlineVariant
                )
            }

            // Config Management Section
            item {
                Text(
                    text = stringResource(R.string.settings_config_section),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(vertical = 8.dp)
                )
            }

            item {
                ConfigManagementCard(
                    exportProgress = exportProgress || configFileState.busy,
                    importProgress = importProgress,
                    onExportClick = {
                        if (configFileState.profile == ConfigFileProfile.NEXT) viewModel.openConfigExportChoicesFrom(configFileState)
                        else if (configFileState.profile == ConfigFileProfile.LEGACY) {
                            launchLegacyExport()
                        }
                    },
                    onImportClick = {
                        if (configFileState.profile == ConfigFileProfile.NEXT) launchConfigImport(false)
                        else if (configFileState.profile == ConfigFileProfile.LEGACY) launchLegacyImport()
                    },
                    exportEnabled = configFileState.businessAvailable && configFileState.profile in setOf(ConfigFileProfile.LEGACY, ConfigFileProfile.NEXT) &&
                        !configFileState.pickerPending && configFileState.preview == null && configFileState.exportChoices == null,
                    importEnabled = configFileState.businessAvailable && (configFileState.profile == ConfigFileProfile.LEGACY || configFileState.canImport) &&
                        !configFileState.pickerPending && configFileState.preview == null && configFileState.exportChoices == null &&
                        (configFileState.progress == null || configFileState.progress?.phase == com.dayforge.data.repository.ConfigImportPhase.OPERATIONS_ACCEPTED),
                    showLegacyHint = configFileState.profile == ConfigFileProfile.LEGACY,
                    footer = { ConfigV2Status(configFileState, { launchConfigImport(true) }, viewModel::refreshConfigState) }
                )
            }

            // Divider
            item {
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 16.dp),
                    color = MaterialTheme.colorScheme.outlineVariant
                )
            }

            // Language Section
            item {
                Text(
                    text = stringResource(R.string.settings_language_section),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(vertical = 8.dp)
                )
            }

            item {
                LanguageSectionCard(
                    currentLanguage = languageCode,
                    onLanguageClick = { showLanguageDialog = true }
                )
            }

            // Divider
            item {
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 16.dp),
                    color = MaterialTheme.colorScheme.outlineVariant
                )
            }

            // Theme Section
            item {
                Text(
                    text = stringResource(R.string.settings_theme_section),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(vertical = 8.dp)
                )
            }

            item {
                ThemeSectionCard(
                    currentTheme = themeMode,
                    onThemeClick = { showThemeDialog = true }
                )
            }

            // Only show light theme selector when in light mode
            if (!effectiveDarkMode) {
                item {
                    LightThemeSelectorCard(
                        currentThemeId = lightColorThemeId,
                        allThemes = allLightThemes,
                        onThemeClick = { showLightThemeDialog = true }
                    )
                }
            }

            // Only show dark theme selector when in dark mode
            if (effectiveDarkMode) {
                item {
                    DarkThemeSelectorCard(
                        currentThemeId = darkColorThemeId,
                        allThemes = allDarkThemes,
                        onThemeClick = { showDarkThemeDialog = true }
                    )
                }
            }

            item {
                if (legacyCompanion == null) Card(onClick = onNavigateToCompanion,
                    modifier = Modifier.fillMaxWidth().testTag("settings-companion-library")) {
                    Column(Modifier.padding(16.dp)) {
                        Text(stringResource(R.string.companion_title), style = MaterialTheme.typography.bodyLarge)
                        Text(stringResource(R.string.companion_entry_summary), style = MaterialTheme.typography.bodySmall)
                    }
                } else Card(modifier = Modifier.fillMaxWidth()) {
                    Row(modifier = Modifier.fillMaxWidth().testTag("settings-count-companion")
                        .toggleable(value = countCompanionEnabled, role = Role.Switch,
                            onValueChange = { viewModel.setLegacyCompanion(legacyCompanion, it) }).padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.settings_count_companion_title), style = MaterialTheme.typography.bodyLarge)
                            Text(stringResource(R.string.settings_count_companion_summary), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Spacer(Modifier.width(16.dp))
                        Switch(checked = countCompanionEnabled, onCheckedChange = null)
                    }
                }
            }

            // Card Color Style Section - placed after theme selectors in Theme Section
            item {
                CardColorStyleSectionCard(
                    currentStyle = cardColorStyle,
                    onStyleClick = { showCardColorStyleDialog = true }
                )
            }

            item {
                Card(onClick = onNavigateToIcons, modifier = Modifier.fillMaxWidth().testTag("settings-icon-library"),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                    Column(Modifier.padding(16.dp)) {
                        Text(stringResource(R.string.icon_library_title), style = MaterialTheme.typography.bodyLarge)
                        Text(stringResource(R.string.icon_library_entry_description), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            // Divider
            item {
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 16.dp),
                    color = MaterialTheme.colorScheme.outlineVariant
                )
            }

            // Permission Section
            item {
                Text(
                    text = stringResource(R.string.settings_permission_section),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(vertical = 8.dp)
                )
            }

            item {
                PermissionSectionCard(
                    onPermissionClick = onNavigateToPermission
                )
            }

            // Divider
            item {
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 16.dp),
                    color = MaterialTheme.colorScheme.outlineVariant
                )
            }

            // Notification Settings Section (NOTIFY-04)
            item {
                Text(
                    text = stringResource(R.string.settings_notification_section),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(vertical = 8.dp)
                )
            }

            item {
                // Global notification toggle
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.settings_global_notifications_title),
                                style = MaterialTheme.typography.bodyLarge
                            )
                            Text(
                                text = stringResource(R.string.settings_global_notifications_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(modifier = Modifier.width(16.dp))
                        Switch(
                            checked = globalNotificationsEnabled,
                            onCheckedChange = { enabled ->
                                viewModel.setGlobalNotificationsEnabled(enabled)
                            }
                        )
                    }
                }
            }

            // Divider
            item {
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 16.dp),
                    color = MaterialTheme.colorScheme.outlineVariant
                )
            }

            // API Token Section
            item {
                Text(
                    text = stringResource(R.string.token_screen_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(vertical = 8.dp)
                )
            }

            item {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onNavigateToToken() },
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Key,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.token_screen_title),
                                style = MaterialTheme.typography.bodyLarge
                            )
                            Text(
                                text = stringResource(R.string.token_empty_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Icon(
                            imageVector = Icons.Rounded.ChevronRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // Divider
            item {
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 16.dp),
                    color = MaterialTheme.colorScheme.outlineVariant
                )
            }

            // Account Section
            item {
                Text(
                    text = stringResource(R.string.settings_account_section),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(vertical = 8.dp)
                )
            }

            item {
                AccountSection(
                    isLoggedIn = isLoggedIn,
                    isAdmin = isAdmin,
                    userEmail = userEmail,
                    onLogoutClick = { showLogoutDialog = true },
                    onLoginClick = onNavigateToLogin,
                    onAdminClick = onNavigateToAdmin
                )
            }
        }
    }

    // Sync Progress Dialog
    if (showSyncProgressDialog) {
        SyncProgressDialog(progress = syncProgress)
    }

    // Sync Error Dialog
    if (showSyncError) {
        SyncErrorDialog(
            message = syncErrorMessage,
            onRetry = { viewModel.retrySync() },
            onDismiss = { viewModel.dismissSyncError() }
        )
    }

    // Logout Sync Confirmation Dialog
    if (showLogoutDialog) {
        LogoutSyncConfirmationDialog(
            isLoggedIn = isLoggedIn,
            isLoggingOut = isLoggingOut,
            onSyncAndLogout = {
                showLogoutDialog = false
                viewModel.syncAndLogout {
                    onNavigateToLogin()
                }
            },
            onDirectLogout = {
                showLogoutDialog = false
                viewModel.directLogout {
                    onNavigateToLogin()
                }
            },
            onDismiss = { showLogoutDialog = false }
        )
    }

    // Active Timer Dialog
    if (showActiveTimerDialog) {
        ActiveTimerDialog(
            habitName = activeTimerHabitName,
            durationSeconds = activeTimerDuration,
            onDismiss = { viewModel.dismissActiveTimerDialog() }
        )
    }

    // Export Progress Dialog
    ConfigV2Dialogs(configFileState, { viewModel.confirmConfigImportFrom(configFileState) },
        { viewModel.dismissConfigPreviewFrom(configFileState) }, { viewModel.abandonConfigImportFrom(configFileState) },
        { viewModel.dismissConfigMessageFrom(configFileState) }, { launchConfigExport() },
        { id, selected -> viewModel.selectConfigItemFrom(configFileState, id, selected) },
        { ref, selected -> viewModel.selectConfigThemeFrom(configFileState, ref, selected) })
    if (exportProgress) {
        ExportProgressDialog()
    }

    // Export Success Dialog
    exportResult?.let { result ->
        if (result.isSuccess) {
            ExportSuccessDialog(
                filePath = result.getOrNull() ?: "",
                onDismiss = { viewModel.dismissLegacyExportResultFrom(legacyConfigFrame) }
            )
        } else {
            ExportErrorDialog(
                message = result.exceptionOrNull()?.message ?: stringResource(R.string.export_error),
                onDismiss = { viewModel.dismissLegacyExportResultFrom(legacyConfigFrame) }
            )
        }
    }

    // Import Progress Dialog
    if (importProgress) {
        ImportProgressDialog()
    }

    // Import Confirmation Dialog
    importConfirmData?.let { data ->
        ImportConfirmDialog(
            data = data,
            onConfirm = { viewModel.confirmLegacyImportFrom(legacyConfigFrame) },
            onCancel = { viewModel.cancelLegacyImportFrom(legacyConfigFrame) }
        )
    }

    // Import Result Dialog
    importResult?.let { result ->
        if (result.isSuccess) {
            ImportSuccessDialog(
                onDismiss = { viewModel.dismissLegacyImportResultFrom(legacyConfigFrame) }
            )
        } else {
            ImportErrorDialog(
                message = result.exceptionOrNull()?.message ?: stringResource(R.string.import_error),
                onDismiss = { viewModel.dismissLegacyImportResultFrom(legacyConfigFrame) }
            )
        }
    }

    // Language Selection Dialog
    if (showLanguageDialog) {
        LanguageSelectionDialog(
            currentLanguage = languageCode,
            onLanguageSelected = { code ->
                viewModel.changeLanguage(code)
                showLanguageDialog = false
            },
            onDismiss = { showLanguageDialog = false }
        )
    }

    // Theme Selection Dialog
    if (showThemeDialog) {
        ThemeSelectionDialog(
            currentTheme = themeMode,
            onThemeSelected = { mode ->
                viewModel.changeTheme(mode)
                showThemeDialog = false
            },
            onDismiss = { showThemeDialog = false }
        )
    }

    // Light Theme Selection Dialog
    if (showLightThemeDialog) {
        GlobalColorThemeSelectionDialog(
            title = stringResource(R.string.settings_light_theme),
            themes = allLightThemes,
            currentThemeId = lightColorThemeId,
            onThemeSelected = { themeId ->
                viewModel.changeLightColorTheme(themeId)
                showLightThemeDialog = false
            },
            onDeleteTheme = { themeId ->
                // Find the theme and show confirmation dialog
                val theme = allLightThemes.find { it.id == themeId }
                if (theme != null) {
                    themeToDelete = theme
                }
            },
            onShowExportOptions = { theme ->
                themeExportOptions = theme
            },
            onEditTheme = { theme ->
                showLightThemeDialog = false
                viewModel.beginThemeEdit(theme)
            },
            onImportTheme = launchThemeImport,
            onDismiss = { showLightThemeDialog = false }
        )
    }

    // Dark Theme Selection Dialog
    if (showDarkThemeDialog) {
        GlobalColorThemeSelectionDialog(
            darkPalette = true,
            title = stringResource(R.string.settings_dark_theme),
            themes = allDarkThemes,
            currentThemeId = darkColorThemeId,
            onThemeSelected = { themeId ->
                viewModel.changeDarkColorTheme(themeId)
                showDarkThemeDialog = false
            },
            onDeleteTheme = { themeId ->
                // Find the theme and show confirmation dialog
                val theme = allDarkThemes.find { it.id == themeId }
                if (theme != null) {
                    themeToDelete = theme
                }
            },
            onShowExportOptions = { theme ->
                themeExportOptions = theme
            },
            onEditTheme = { theme ->
                showDarkThemeDialog = false
                viewModel.beginThemeEdit(theme)
            },
            onImportTheme = launchThemeImport,
            onDismiss = { showDarkThemeDialog = false }
        )
    }

    if (themeEditor.open) {
        ThemeEditorDialog(themeEditor, viewModel::renameEditedTheme, viewModel::changeEditedColor,
            viewModel::resetEditedColor, viewModel::previewEditedTheme, viewModel::confirmEditedTheme,
            viewModel::backToThemeEdit, viewModel::cancelThemeEdit)
    }
    themeEditor.saved?.let {
        AlertDialog(onDismissRequest = viewModel::dismissThemeEditResult,
            title = { Text(stringResource(R.string.theme_editor_saved)) },
            text = { Text(stringResource(R.string.theme_editor_saved_hint, it.revision)) },
            confirmButton = { TextButton(onClick = viewModel::dismissThemeEditResult) { Text(stringResource(R.string.common_ok)) } })
    }

    // Card Color Style Selection Dialog
    if (showCardColorStyleDialog) {
        CardColorStyleSelectionDialog(
            currentStyle = cardColorStyle,
            onStyleSelected = { style ->
                viewModel.changeCardColorStyle(style)
                showCardColorStyleDialog = false
            },
            onDismiss = { showCardColorStyleDialog = false }
        )
    }

    // Theme Import Progress Dialog
    if (themeImportProgress) {
        AlertDialog(
            onDismissRequest = { },
            icon = {
                Icon(
                    imageVector = Icons.Rounded.Downloading,
                    contentDescription = null
                )
            },
            title = { Text(stringResource(R.string.theme_importing)) },
            text = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center
                ) {
                    CircularProgressIndicator()
                }
            },
            confirmButton = { }
        )
    }

    // Theme Export Progress Dialog
    if (themeExportProgress) {
        AlertDialog(
            onDismissRequest = { },
            icon = {
                Icon(
                    imageVector = Icons.Rounded.IosShare,
                    contentDescription = null
                )
            },
            title = { Text(stringResource(R.string.theme_exporting)) },
            text = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center
                ) {
                    CircularProgressIndicator()
                }
            },
            confirmButton = { }
        )
    }

    // Theme Export Result Dialog
    themeExportResult?.let { result ->
        AlertDialog(
            onDismissRequest = { viewModel.dismissThemeExportResult() },
            icon = {
                Icon(
                    imageVector = if (result.isSuccess) Icons.Rounded.Check else Icons.Rounded.Error,
                    contentDescription = null,
                    tint = if (result.isSuccess) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                )
            },
            title = {
                Text(if (result.isSuccess) stringResource(R.string.theme_export_success) else stringResource(R.string.theme_export_error))
            },
            text = {
                if (!result.isSuccess) {
                    Text(com.dayforge.ui.theme.themeErrorMessage(result.exceptionOrNull()))
                }
            },
            confirmButton = {
                TextButton(onClick = { viewModel.dismissThemeExportResult() }) {
                    Text(stringResource(R.string.common_ok))
                }
            }
        )
    }

    // Theme Import Result Dialog
    themeImportResult?.let { result ->
        AlertDialog(
            onDismissRequest = { viewModel.dismissThemeImportResult() },
            icon = {
                Icon(
                    imageVector = if (result.isSuccess) Icons.Rounded.Check else Icons.Rounded.Error,
                    contentDescription = null,
                    tint = if (result.isSuccess) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                )
            },
            title = {
                Text(if (result.isSuccess) stringResource(R.string.theme_import_success) else stringResource(R.string.theme_import_error))
            },
            text = {
                if (result.isSuccess) {
                    val theme = result.getOrNull()
                    Text(stringResource(R.string.theme_import_success_message, theme ?: ""))
                } else {
                    Text(com.dayforge.ui.theme.themeErrorMessage(result.exceptionOrNull()))
                }
            },
            confirmButton = {
                TextButton(onClick = { viewModel.dismissThemeImportResult() }) {
                    Text(stringResource(R.string.common_ok))
                }
            }
        )
    }

    // Theme Delete Result Dialog
    themeDeleteResult?.let { result ->
        AlertDialog(
            onDismissRequest = { viewModel.dismissThemeDeleteResult() },
            icon = {
                Icon(
                    imageVector = if (result.isSuccess) Icons.Rounded.Check else Icons.Rounded.Error,
                    contentDescription = null
                )
            },
            title = {
                Text(if (result.isSuccess) stringResource(R.string.theme_delete_success) else stringResource(R.string.theme_delete_error))
            },
            text = {
                if (!result.isSuccess) {
                    Text(com.dayforge.ui.theme.themeErrorMessage(result.exceptionOrNull()))
                }
            },
            confirmButton = {
                TextButton(onClick = { viewModel.dismissThemeDeleteResult() }) {
                    Text(stringResource(R.string.common_ok))
                }
            }
        )
    }

    // Theme Delete Confirmation Dialog
    themeToDelete?.let { theme ->
        AlertDialog(
            onDismissRequest = { themeToDelete = null },
            icon = {
                Icon(
                    imageVector = Icons.Rounded.Delete,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error
                )
            },
            title = {
                Text(stringResource(R.string.theme_delete))
            },
            text = {
                Text(stringResource(R.string.color_theme_delete_confirm, theme.name))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (themeToDelete === theme) {
                            themeToDelete = null
                            viewModel.deleteCustomTheme(theme)
                        }
                    }
                ) {
                    Text(
                        stringResource(R.string.action_delete),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { themeToDelete = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    themeExportOptions?.let { theme ->
        AlertDialog(
            onDismissRequest = { themeExportOptions = null },
            title = { Text(stringResource(R.string.theme_export_complete)) },
            text = { Text(stringResource(R.string.theme_export_complete_hint)) },
            confirmButton = {
                TextButton(onClick = {
                    if (themeExportOptions !== theme) return@TextButton
                    themeExportOptions = null
                    coroutineScope.launch {
                        viewModel.prepareThemeExport(theme)?.let {
                            try { themeExportLauncher.launch(it) }
                            catch (error: Exception) { viewModel.themeExportPickerFailed(error) }
                        }
                    }
                }) { Text(stringResource(R.string.theme_export)) }
            },
            dismissButton = {
                TextButton(onClick = { themeExportOptions = null }) { Text(stringResource(R.string.action_cancel)) }
            }
        )
    }
    if (!themeImportProgress && themeImportResult == null) themePreview?.let { preview ->
        ThemeImportPreviewDialog(preview, { viewModel.confirmThemeImport(preview) }, viewModel::cancelThemeImport)
    }
    themeActionError?.let { error ->
        AlertDialog(
            onDismissRequest = viewModel::dismissThemeActionError,
            title = { Text(stringResource(R.string.theme_unavailable)) },
            text = { Text(com.dayforge.ui.theme.themeErrorMessage(error)) },
            confirmButton = {
                TextButton(onClick = viewModel::dismissThemeActionError) { Text(stringResource(R.string.common_ok)) }
            }
        )
    }

    if (showRejectedChanges) {
        RejectedChangesDialog(
            changes = rejectedChanges,
            conflicts = syncConflicts,
            timerCommands = rejectedTimerCommands,
            problems = syncProblems,
            onPreviewRecovery = {
                showRejectedChanges = false
                viewModel.previewRecoveryFrom(problemFrame, it)
            },
            onDismiss = { showRejectedChanges = false },
            onRetry = { id -> rejectedChanges.singleOrNull { it.id == id }?.let { viewModel.retryRejectedChangeFrom(problemFrame, it) } },
            onRetryTimerCommand = { id -> rejectedTimerCommands.singleOrNull { it.id == id }?.let { viewModel.retryRejectedTimerCommandFrom(problemFrame, it) } },
            onCancelTimerAndUseServer = {
                showRejectedChanges = false
                rejectedTimerToCancel = RejectedTimerConfirmation(problemFrame, it, legacyProblems?.session)
            },
            onUseServer = { id -> syncConflicts.singleOrNull { it.id == id }?.let { viewModel.resolveConflictUseServerFrom(problemFrame, it) } },
            onUseLocal = { id -> syncConflicts.singleOrNull { it.id == id }?.let { viewModel.resolveConflictUseLocalFrom(problemFrame, it) } },
            onDiscard = {
                showRejectedChanges = false
                rejectedChangeToDiscard = RejectedChangeConfirmation(problemFrame, it, legacyProblems?.session)
            }
        )
    }
    if (recoveryState != RecoveryUiState.Hidden) RecoveryConfirmationDialog(recoveryState,
        onDismiss = { viewModel.dismissRecoveryFrom(recoveryFrame) }, onRefresh = { viewModel.refreshRecoveryFrom(recoveryFrame) },
        onApprove = { viewModel.approveRecoveryFrom(recoveryFrame, it) }, onConfirm = { viewModel.confirmRecoveryFrom(recoveryFrame) })
    rejectedChangeToDiscard?.takeIf { legacyProblems != null && legacyProblems.session == it.session &&
        it.frame?.isCurrent() != false && it.row in legacyProblems.changes }?.let { confirmation ->
        val change = confirmation.row
        AlertDialog(
            onDismissRequest = { if (rejectedChangeToDiscard === confirmation) rejectedChangeToDiscard = null },
            title = { Text(stringResource(R.string.sync_rejected_discard_title)) },
            text = { Text(stringResource(R.string.sync_rejected_discard_message)) },
            confirmButton = {
                TextButton(onClick = {
                    if (rejectedChangeToDiscard === confirmation) {
                        rejectedChangeToDiscard = null
                        viewModel.discardRejectedChangeFrom(confirmation.frame, change)
                    }
                }) { Text(stringResource(R.string.action_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { if (rejectedChangeToDiscard === confirmation) rejectedChangeToDiscard = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
    rejectedTimerToCancel?.takeIf { legacyProblems != null && legacyProblems.session == it.session &&
        it.frame?.isCurrent() != false && it.row in legacyProblems.timers }?.let { confirmation ->
        val command = confirmation.row
        AlertDialog(
            onDismissRequest = { if (rejectedTimerToCancel === confirmation) rejectedTimerToCancel = null },
            title = { Text(stringResource(R.string.sync_rejected_timer_cancel_title)) },
            text = { Text(stringResource(R.string.sync_rejected_timer_cancel_message)) },
            confirmButton = {
                TextButton(onClick = {
                    if (rejectedTimerToCancel === confirmation) {
                        rejectedTimerToCancel = null
                        viewModel.cancelRejectedTimerCommandAndUseServerFrom(confirmation.frame, command)
                    }
                }) { Text(stringResource(R.string.sync_rejected_timer_cancel_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { if (rejectedTimerToCancel === confirmation) rejectedTimerToCancel = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}
