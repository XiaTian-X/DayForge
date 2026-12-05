package com.dayforge.ui.screens.token

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import com.dayforge.data.api.dto.ApiTokenCreateRequest
import com.dayforge.data.api.dto.TokenTargets
import com.dayforge.domain.model.isContractName
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.dayforge.R
import com.dayforge.data.api.dto.ApiTokenListResponse
import com.dayforge.data.api.dto.ApiTokenResponse

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TokenScreen(
    onNavigateBack: () -> Unit,
    viewModel: TokenViewModel = hiltViewModel()
) {
    val targets by viewModel.targets.collectAsState()
    val listAvailable by viewModel.listAvailable.collectAsState()
    val tokens by viewModel.tokens.collectAsState()
    val createdToken by viewModel.createdToken.collectAsState()
    val isLoading by viewModel.isLoading.collectAsState()
    val error by viewModel.error.collectAsState()

    var showCreateDialog by remember { mutableStateOf(false) }
    var showDeleteDialog by remember { mutableStateOf<ApiTokenListResponse?>(null) }
    var showTokenDialog by remember { mutableStateOf<ApiTokenResponse?>(null) }

    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }

    // Show created token dialog
    LaunchedEffect(createdToken) {
        createdToken?.let { token ->
            showTokenDialog = token
            viewModel.clearCreatedToken()
        }
    }

    // Show error
    LaunchedEffect(error) {
        error?.let {
            snackbarHostState.showSnackbar(context.getString(it))
            viewModel.clearError()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.token_screen_title)) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { if (!isLoading) { viewModel.loadTargets(); showCreateDialog = true } }) {
                Icon(Icons.Default.Add, contentDescription = stringResource(R.string.token_create))
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            if (!listAvailable && !isLoading) {
                Column(Modifier.padding(16.dp)) {
                    Text(stringResource(R.string.token_unavailable))
                    TextButton(onClick = viewModel::loadTokens) { Text(stringResource(R.string.admin_refresh)) }
                }
            } else if (tokens.isEmpty() && !isLoading) {
                // Empty state
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text(
                        text = stringResource(R.string.token_empty),
                        style = MaterialTheme.typography.bodyLarge
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.token_empty_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                // Token list
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(tokens, key = { it.id }) { token ->
                        TokenCard(
                            token = token,
                            enabled = !isLoading,
                            onDelete = { showDeleteDialog = token }
                        )
                    }
                }
            }

            // Loading indicator
            if (isLoading) {
                CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.Center)
                )
            }
        }
    }

    // Create dialog
    if (showCreateDialog) {
        CreateTokenDialog(
            targets = targets,
            busy = isLoading,
            onDismiss = { showCreateDialog = false },
            onCreate = { request ->
                viewModel.createToken(request)
                showCreateDialog = false
            }
        )
    }

    // Delete confirmation dialog
    showDeleteDialog?.let { token ->
        AlertDialog(
            onDismissRequest = { showDeleteDialog = null },
            title = { Text(stringResource(R.string.token_delete_title)) },
            text = { Text(stringResource(R.string.token_delete_message, token.name)) },
            confirmButton = {
                TextButton(enabled = !isLoading, onClick = {
                    viewModel.deleteToken(token.id, token.revocation_id)
                    showDeleteDialog = null
                }) {
                    Text(stringResource(R.string.action_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteDialog = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    // Show created token dialog
    showTokenDialog?.let { token ->
        CreatedTokenDialog(
            token = token,
            onDismiss = { showTokenDialog = null },
            onCopy = { copyToClipboard(context, token.token ?: "") }
        )
    }
}

@Composable
fun TokenCard(
    token: ApiTokenListResponse,
    onDelete: () -> Unit,
    enabled: Boolean = true
) {
    Card(
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = token.name,
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(if (token.active) stringResource(R.string.token_grant_summary,
                        token.device_id.orEmpty(), token.metric_uuid.orEmpty(), token.expires_at.orEmpty().take(10))
                        else stringResource(R.string.token_inactive), style = MaterialTheme.typography.bodySmall)
                    Text(
                        text = token.prefix,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(enabled = enabled, onClick = onDelete) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = stringResource(R.string.token_delete),
                        tint = MaterialTheme.colorScheme.error
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = stringResource(R.string.token_created, token.created_at.take(10)),
                    style = MaterialTheme.typography.bodySmall
                )
                token.last_used_at?.let {
                    Text(
                        text = stringResource(R.string.token_last_used, it.take(10)),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }
    }
}

@Composable
private fun <T> TargetMenu(label: String, items: List<T>, selected: T?, text: (T) -> String, choose: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }, enabled = items.isNotEmpty()) {
            Text(selected?.let(text) ?: label)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            items.forEach { item ->
                DropdownMenuItem(text = { Text(text(item)) }, onClick = { choose(item); expanded = false })
            }
        }
    }
}

@Composable
fun CreateTokenDialog(
    targets: TokenTargets?,
    onDismiss: () -> Unit,
    onCreate: (ApiTokenCreateRequest) -> Unit,
    busy: Boolean = false
) {
    var name by remember { mutableStateOf("") }
    var expires by remember { mutableStateOf("30") }
    var deviceId by remember(targets) { mutableStateOf<String?>(null) }
    var metricId by remember(targets) { mutableStateOf<String?>(null) }
    val devices = targets?.devices.orEmpty()
    val metrics = targets?.metrics.orEmpty()
    val device = devices.singleOrNull { it.device_id == deviceId }
    val metric = metrics.singleOrNull { it.metric_uuid == metricId }
    val days = expires.toIntOrNull()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.token_create_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.token_scope_hint))
                when {
                    busy -> CircularProgressIndicator()
                    targets == null -> Text(stringResource(R.string.token_unavailable))
                    devices.isEmpty() || metrics.isEmpty() -> Text(stringResource(R.string.token_no_targets))
                }
                TargetMenu(stringResource(R.string.token_device), devices, device,
                    { it.name + " · " + it.device_id.takeLast(8) }) { deviceId = it.device_id }
                TargetMenu(stringResource(R.string.token_metric), metrics, metric,
                    { it.name + " (" + it.unit + ") · " + it.metric_uuid.takeLast(8) }) { metricId = it.metric_uuid }
                OutlinedTextField(value = name, onValueChange = { name = it },
                    label = { Text(stringResource(R.string.token_name_label)) }, singleLine = true)
                OutlinedTextField(value = expires, onValueChange = { expires = it },
                    label = { Text(stringResource(R.string.token_expires_label)) }, singleLine = true)
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && device != null && metric != null && isContractName(name, 100) &&
                days != null && days in 1..90, onClick = {
                val source = requireNotNull(device)
                onCreate(ApiTokenCreateRequest(name, requireNotNull(days), source.device_id,
                    requireNotNull(metric).metric_uuid, source.source_type))
            }) { Text(stringResource(R.string.action_create)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } }
    )
}

@Composable
fun CreatedTokenDialog(
    token: ApiTokenResponse,
    onDismiss: () -> Unit,
    onCopy: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.token_created_title)) },
        text = {
            Column {
                Text(stringResource(R.string.token_created_message))
                Spacer(modifier = Modifier.height(16.dp))
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = token.token ?: "",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(onClick = onCopy) {
                            Icon(
                                Icons.Default.ContentCopy,
                                contentDescription = stringResource(R.string.token_copy)
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.token_created_warning),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_done))
            }
        }
    )
}

private fun copyToClipboard(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val clip = ClipData.newPlainText("API Token", text)
    clip.description.extras = android.os.PersistableBundle().apply {
        putBoolean("android.content.extra.IS_SENSITIVE", true)
    }
    clipboard.setPrimaryClip(clip)
}
