package com.dayforge.ui.screens.admin

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.dayforge.R
import com.dayforge.data.api.dto.AdminUserResponse
import com.dayforge.data.api.dto.ApiTokenListResponse

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AdminScreen(
    viewModel: AdminViewModel = hiltViewModel(),
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val users by viewModel.users.collectAsState()
    val isLoading by viewModel.isLoading.collectAsState()
    val errorMessage by viewModel.errorMessage.collectAsState()
    val resetUser by viewModel.resetPasswordDialog.collectAsState()
    val resetPasswordInput by viewModel.resetPasswordInput.collectAsState()
    val selectedUser by viewModel.selectedUser.collectAsState()
    val tokenListAvailable by viewModel.tokenListAvailable.collectAsState()
    val userTokens by viewModel.userTokens.collectAsState()
    val tokensLoading by viewModel.tokensLoading.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current

    var showCreateUserDialog by remember { mutableStateOf(false) }
    var showDeleteTokenDialog by remember(selectedUser?.publicId) { mutableStateOf<Pair<String, ApiTokenListResponse>?>(null) }

    LaunchedEffect(Unit) {
        viewModel.event.collect { event ->
            when (event) {
                is AdminViewModel.AdminEvent.PasswordResetSuccess -> {
                    snackbarHostState.showSnackbar(
                        context.getString(R.string.admin_password_reset_success, event.username)
                    )
                }
                is AdminViewModel.AdminEvent.UserCreated -> {
                    showCreateUserDialog = false
                    snackbarHostState.showSnackbar(
                        context.getString(R.string.admin_user_created_success, event.username)
                    )
                }
            }
        }
    }

    LaunchedEffect(errorMessage) {
        errorMessage?.takeIf { users.isNotEmpty() }?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearError()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.admin_title)) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.action_back)
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { showCreateUserDialog = true }, enabled = !isLoading) {
                        Icon(
                            imageVector = Icons.Default.Add,
                            contentDescription = stringResource(R.string.admin_create_user)
                        )
                    }
                    IconButton(onClick = { viewModel.loadUsers() }, enabled = !isLoading) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = stringResource(R.string.admin_refresh)
                        )
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        modifier = modifier
    ) { padding ->
        Box(modifier = Modifier.padding(padding).fillMaxSize()) {
            when {
                isLoading && users.isEmpty() -> {
                    CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                }
                errorMessage != null && users.isEmpty() -> {
                    Column(
                        modifier = Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = errorMessage ?: "",
                            color = MaterialTheme.colorScheme.error
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Button(onClick = { viewModel.loadUsers() }) {
                            Text(stringResource(R.string.action_retry))
                        }
                    }
                }
                else -> {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(users, key = { "user_${it.publicId}" }) { user ->
                            UserCard(
                                enabled = !isLoading && !tokensLoading,
                                user = user,
                                isSelected = selectedUser?.publicId == user.publicId,
                                onToggleStatus = { viewModel.toggleUserStatus(user) },
                                onResetPassword = { viewModel.showResetPasswordDialog(user) },
                                onSelect = { viewModel.selectUser(user) }
                            )
                        }

                        // Token management section
                        if (selectedUser != null) {
                            item(key = "token_header") {
                                Spacer(modifier = Modifier.height(8.dp))
                                TokenManagementHeader(
                                    enabled = !tokensLoading && !isLoading,
                                    username = selectedUser!!.username,
                                    onDismiss = { viewModel.dismissSelectedUser() },
                                    onRefresh = { viewModel.loadUserTokens(selectedUser!!.publicId) }
                                )
                            }

                            if (tokensLoading) {
                                item(key = "token_loading") {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(16.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        CircularProgressIndicator()
                                    }
                                }
                            } else if (!tokenListAvailable) {
                                item { Text(stringResource(R.string.token_unavailable)) }
                            } else if (userTokens.isEmpty()) {
                                item(key = "token_empty") {
                                    Text(
                                        text = stringResource(R.string.token_empty),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(16.dp)
                                    )
                                }
                            } else {
                                items(userTokens, key = { "token_${it.revocation_id}" }) { token ->
                                    AdminTokenCard(
                                        token = token,
                                        onDelete = { if (!tokensLoading) showDeleteTokenDialog = selectedUser!!.publicId to token }
                                    )
                                }
                            }
                        }
                    }
                }
            }
            if (isLoading && users.isNotEmpty()) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }
    }

    if (resetUser != null) {
        ResetPasswordDialog(
            busy = isLoading,
            username = resetUser!!.username,
            passwordInput = resetPasswordInput,
            onPasswordChange = { viewModel.onResetPasswordInputChange(it) },
            onConfirm = { viewModel.confirmResetPassword() },
            onDismiss = { viewModel.dismissResetPasswordDialog() }
        )
    }

    if (showCreateUserDialog) {
        CreateUserDialog(
            busy = isLoading,
            onDismiss = { showCreateUserDialog = false },
            onCreate = viewModel::createUser
        )
    }

    // Token dialogs
    showDeleteTokenDialog?.let { (owner, token) ->
        AlertDialog(
            onDismissRequest = { showDeleteTokenDialog = null },
            title = { Text(stringResource(R.string.token_delete_title)) },
            text = { Text(stringResource(R.string.token_delete_message, token.name)) },
            confirmButton = {
                TextButton(enabled = !tokensLoading, onClick = {
                    viewModel.deleteUserToken(owner, token.id, token.revocation_id)
                    showDeleteTokenDialog = null
                }) {
                    Text(stringResource(R.string.action_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteTokenDialog = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }


}

@Composable
private fun CreateUserDialog(
    busy: Boolean = false,
    onDismiss: () -> Unit,
    onCreate: (String, String, Boolean) -> Unit
) {
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var isAdmin by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.admin_create_user)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    label = { Text(stringResource(R.string.login_username)) },
                    singleLine = true
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text(stringResource(R.string.login_password_label)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation()
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = isAdmin, onCheckedChange = { isAdmin = it })
                    Text(stringResource(R.string.admin_grant_admin))
                }
            }
        },
        confirmButton = {
            Button(enabled = !busy, onClick = { onCreate(username, password, isAdmin) }) {
                if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else Text(stringResource(R.string.action_create))
            }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        }
    )
}

@Composable
private fun UserCard(
    user: AdminUserResponse,
    isSelected: Boolean,
    onToggleStatus: () -> Unit,
    onResetPassword: () -> Unit,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    Card(
        enabled = enabled,
        onClick = onSelect,
        modifier = modifier.fillMaxWidth(),
        colors = if (isSelected) CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer
        ) else CardDefaults.cardColors()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = user.username,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    if (!user.email.isNullOrBlank()) {
                        Text(
                            text = user.email,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (user.isAdmin) {
                            AssistChip(
                                onClick = {},
                                label = { Text(stringResource(R.string.admin_badge_admin)) }
                            )
                        }
                        if (!user.isActive) {
                            AssistChip(
                                onClick = {},
                                label = { Text(stringResource(R.string.admin_badge_disabled)) },
                                colors = AssistChipDefaults.assistChipColors(
                                    containerColor = MaterialTheme.colorScheme.errorContainer
                                )
                            )
                        }
                    }
                }
                Switch(
                    enabled = enabled,
                    checked = user.isActive,
                    onCheckedChange = { onToggleStatus() }
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(enabled = enabled, onClick = onResetPassword) {
                    Text(stringResource(R.string.admin_reset_password))
                }
            }
        }
    }
}

@Composable
private fun TokenManagementHeader(
    enabled: Boolean = true,
    username: String,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer
        )
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.admin_user_tokens, username),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                IconButton(enabled = enabled, onClick = onDismiss) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = stringResource(R.string.action_cancel)
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(enabled = enabled, onClick = onRefresh) {
                    Icon(
                        Icons.Default.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(stringResource(R.string.admin_refresh))
                }
            }
        }
    }
}

@Composable
private fun AdminTokenCard(
    token: ApiTokenListResponse,
    onDelete: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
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
                        style = MaterialTheme.typography.titleSmall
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
                IconButton(onClick = onDelete) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = stringResource(R.string.token_delete),
                        tint = MaterialTheme.colorScheme.error
                    )
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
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
private fun ResetPasswordDialog(
    busy: Boolean = false,
    username: String,
    passwordInput: String,
    onPasswordChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.admin_reset_password_title, username)) },
        text = {
            OutlinedTextField(
                enabled = !busy,
                value = passwordInput,
                onValueChange = onPasswordChange,
                label = { Text(stringResource(R.string.admin_new_password)) },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = onConfirm) {
                if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else Text(stringResource(R.string.admin_confirm))
            }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}
