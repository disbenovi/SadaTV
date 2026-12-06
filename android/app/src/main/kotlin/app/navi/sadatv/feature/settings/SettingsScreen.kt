package app.navi.sadatv.feature.settings

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Backup
import androidx.compose.material.icons.rounded.Category
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.Gavel
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import app.navi.sadatv.BuildConfig
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.tivi_core.BackupSummary
import uniffi.tivi_core.PlaylistSummary

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    uiState: SettingsUiState,
    effects: SharedFlow<SettingsEffect>,
    onAction: (SettingsAction) -> Unit,
    onExportBackup: suspend (String) -> Result<ByteArray>,
    onImportBackup: suspend (String, ByteArray) -> Result<BackupSummary>,
    onNavigateBack: () -> Unit,
    onAddPlaylist: () -> Unit,
    onEditPlaylist: (String) -> Unit,
    onShowMessage: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var showGroupEditor by remember { mutableStateOf(false) }
    var showPinGateForGroups by remember { mutableStateOf(false) }
    var pinGateError by remember { mutableStateOf<String?>(null) }
    var showSetPinDialog by remember { mutableStateOf(false) }
    var showLicensesDialog by remember { mutableStateOf(false) }
    var pendingBackupMode by remember { mutableStateOf<BackupMode?>(null) }
    var backupPassphrase by remember { mutableStateOf("") }

    LaunchedEffect(effects) {
        effects.collect { effect ->
            when (effect) {
                is SettingsEffect.ShowMessage -> onShowMessage(effect.message)
                is SettingsEffect.PinVerificationResult -> {
                    if (effect.success) {
                        pinGateError = null
                        showPinGateForGroups = false
                        showGroupEditor = true
                    } else {
                        pinGateError = "Incorrect PIN. Try again."
                    }
                }
            }
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri: Uri? ->
        val passphrase = backupPassphrase
        backupPassphrase = ""
        if (uri == null || passphrase.isBlank()) return@rememberLauncherForActivityResult
        scope.launch {
            val result = onExportBackup(passphrase)
            result.fold(
                onSuccess = { bytes ->
                    val written = withContext(Dispatchers.IO) {
                        runCatching {
                            context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                        }.isSuccess
                    }
                    onShowMessage(
                        if (written) "Encrypted .tivibackup exported (${bytes.size} bytes)."
                        else "Unable to write backup file.",
                    )
                },
                onFailure = { err ->
                    onShowMessage(err.message ?: "Backup export failed.")
                },
            )
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        val passphrase = backupPassphrase
        backupPassphrase = ""
        if (uri == null || passphrase.isBlank()) return@rememberLauncherForActivityResult
        scope.launch {
            val payload = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                }.getOrNull()
            }
            if (payload == null) {
                onShowMessage("Unable to read backup file.")
                return@launch
            }
            onImportBackup(passphrase, payload).fold(
                onSuccess = { summary ->
                    onShowMessage(
                        "Restored ${summary.playlistCount} playlist(s), ${summary.favoriteCount} favorite(s), ${summary.customGroupCount} custom group(s).",
                    )
                },
                onFailure = { err ->
                    onShowMessage(err.message ?: "Backup restore failed (check passphrase).")
                },
            )
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (uiState.isBusy) {
                item(key = "busy-bar") {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }

            if (uiState.errorMessage != null) {
                item(key = "error-card") {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                        shape = RoundedCornerShape(16.dp),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = uiState.errorMessage,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { onAction(SettingsAction.DismissError) }) {
                                Text("Dismiss")
                            }
                        }
                    }
                }
            }

            // Section 1: Playlists
            item(key = "hdr-playlists") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "Playlists (${uiState.playlists.size})",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    FilledTonalButton(onClick = onAddPlaylist) {
                        Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Add Source")
                    }
                }
            }

            items(uiState.playlists, key = { "pl-${it.id}" }) { playlist ->
                PlaylistSettingsRow(
                    playlist = playlist,
                    onRefresh = { onAction(SettingsAction.RefreshPlaylist(playlist.id)) },
                    onEdit = { onEditPlaylist(playlist.id) },
                    onDelete = { onAction(SettingsAction.DeletePlaylist(playlist.id)) },
                )
            }

            // Section 2: Appearance
            item(key = "card-appearance") {
                ElevatedCard(shape = RoundedCornerShape(20.dp)) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.Palette, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(8.dp))
                            Text("Appearance", style = MaterialTheme.typography.titleMedium)
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Pitch-Black AMOLED Dark Mode", style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    "True #000000 surfaces paired with Material You Dynamic Color.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = uiState.settings.amoledBlack,
                                onCheckedChange = { onAction(SettingsAction.SetAmoledBlack(it)) },
                            )
                        }
                    }
                }
            }

            // Section 3: Custom Groups & Privacy Lock
            item(key = "card-privacy") {
                ElevatedCard(shape = RoundedCornerShape(20.dp)) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(8.dp))
                            Text("Custom Groups & Privacy Lock", style = MaterialTheme.typography.titleMedium)
                        }
                        FilledTonalButton(
                            onClick = {
                                if (uiState.hasPinConfigured && !uiState.isUnlockedSession) {
                                    pinGateError = null
                                    showPinGateForGroups = true
                                } else {
                                    showGroupEditor = true
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Rounded.Category, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("Manage Custom Groups & Hidden Categories")
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.weight(1f),
                            ) {
                                Icon(Icons.Rounded.Fingerprint, contentDescription = null, modifier = Modifier.size(20.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Unlock with Biometrics", style = MaterialTheme.typography.bodyMedium)
                            }
                            Switch(
                                checked = uiState.settings.biometricLockEnabled,
                                onCheckedChange = { onAction(SettingsAction.SetBiometricLock(it)) },
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledTonalButton(onClick = { showSetPinDialog = true }) {
                                Text(if (uiState.hasPinConfigured) "Change PIN" else "Set 4–6 Digit PIN")
                            }
                            if (uiState.hasPinConfigured) {
                                TextButton(
                                    onClick = {
                                        onAction(SettingsAction.ClearPin(oldPin = null, biometricAuthorized = true))
                                    },
                                ) {
                                    Text("Clear PIN")
                                }
                            }
                        }
                    }
                }
            }

            // Section 4: Storage & DVR Limits
            item(key = "card-storage-dvr") {
                ElevatedCard(shape = RoundedCornerShape(20.dp)) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text("Downloads & DVR Safety Limits", style = MaterialTheme.typography.titleMedium)
                        Text("Free disk space reserve floor", style = MaterialTheme.typography.labelLarge)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(
                                1_073_741_824L to "1 GiB",
                                2_147_483_648L to "2 GiB",
                                4_294_967_296L to "4 GiB",
                            ).forEach { (bytes, label) ->
                                FilterChip(
                                    selected = uiState.settings.storageReserveBytes == bytes,
                                    onClick = { onAction(SettingsAction.SetStorageReserveBytes(bytes)) },
                                    label = { Text(label) },
                                )
                            }
                        }
                        Text("Maximum single DVR recording duration", style = MaterialTheme.typography.labelLarge)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(
                                3_600L to "1 hour",
                                7_200L to "2 hours",
                                14_400L to "4 hours",
                            ).forEach { (secs, label) ->
                                FilterChip(
                                    selected = uiState.settings.dvrMaxDurationSecs == secs,
                                    onClick = { onAction(SettingsAction.SetDvrMaxDurationSecs(secs)) },
                                    label = { Text(label) },
                                )
                            }
                        }
                    }
                }
            }

            // Section 5: Encrypted Local Backup (.tivibackup)
            item(key = "card-backup") {
                ElevatedCard(shape = RoundedCornerShape(20.dp)) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text("Encrypted Local Backup (.tivibackup)", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Exports playlists, favorites, custom groups, watch progress, and rules encrypted with AES-256-GCM.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledTonalButton(
                                onClick = {
                                    backupPassphrase = ""
                                    pendingBackupMode = BackupMode.EXPORT
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Icon(Icons.Rounded.Backup, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Export")
                            }
                            FilledTonalButton(
                                onClick = {
                                    backupPassphrase = ""
                                    pendingBackupMode = BackupMode.IMPORT
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Icon(Icons.Rounded.Restore, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Restore")
                            }
                        }
                    }
                }
            }

            // Section 6: Open-source licenses
            item(key = "card-licenses") {
                ElevatedCard(shape = RoundedCornerShape(20.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Rounded.Gavel, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(8.dp))
                            Column {
                                Text("SadaTV v${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.titleSmall)
                                Text(
                                    "100% local-first • Rust Core + Material 3 Expressive",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        Spacer(Modifier.width(8.dp))
                        TextButton(onClick = { showLicensesDialog = true }) {
                            Text("Licenses", maxLines = 1, softWrap = false)
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }

    if (showPinGateForGroups) {
        BiometricPinGateDialog(
            title = "Unlock Category Privacy",
            subtitle = "Authenticate to manage custom groups and hidden/locked categories.",
            allowBiometric = uiState.settings.biometricLockEnabled,
            errorText = pinGateError,
            onVerifyPin = { pin -> onAction(SettingsAction.VerifyPinForSession(pin)) },
            onBiometricSuccess = { onAction(SettingsAction.MarkBiometricSessionUnlocked) },
            onDismiss = { showPinGateForGroups = false },
        )
    }

    if (showGroupEditor) {
        GroupEditorSheet(
            customGroups = uiState.customGroups,
            categories = uiState.categories,
            onCreateCustomGroup = { onAction(SettingsAction.CreateCustomGroup(it)) },
            onDeleteCustomGroup = { onAction(SettingsAction.DeleteCustomGroup(it)) },
            onToggleCategoryHidden = { id, hidden -> onAction(SettingsAction.SetCategoryHidden(id, hidden)) },
            onToggleCategoryLocked = { id, locked -> onAction(SettingsAction.SetCategoryLocked(id, locked)) },
            onDismiss = { showGroupEditor = false },
        )
    }

    if (showSetPinDialog) {
        var pinDraft by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showSetPinDialog = false },
            title = { Text("Set Privacy PIN") },
            text = {
                OutlinedTextField(
                    value = pinDraft,
                    onValueChange = { if (it.length <= 6 && it.all(Char::isDigit)) pinDraft = it },
                    label = { Text("4–6 digit PIN") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        onAction(SettingsAction.SetNewPin(pinDraft))
                        showSetPinDialog = false
                    },
                    enabled = pinDraft.length >= 4,
                ) { Text("Save PIN") }
            },
            dismissButton = {
                TextButton(onClick = { showSetPinDialog = false }) { Text("Cancel") }
            },
        )
    }

    val mode = pendingBackupMode
    if (mode != null) {
        AlertDialog(
            onDismissRequest = { pendingBackupMode = null },
            title = {
                Text(if (mode == BackupMode.EXPORT) "Encrypt Backup" else "Decrypt Backup")
            },
            text = {
                OutlinedTextField(
                    value = backupPassphrase,
                    onValueChange = { backupPassphrase = it },
                    label = { Text("Backup passphrase (min 6 chars)") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingBackupMode = null
                        if (mode == BackupMode.EXPORT) {
                            exportLauncher.launch("sadatv-backup.tivibackup")
                        } else {
                            importLauncher.launch(arrayOf("*/*"))
                        }
                    },
                    enabled = backupPassphrase.length >= 6,
                ) {
                    Text(if (mode == BackupMode.EXPORT) "Choose File" else "Select Backup")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingBackupMode = null }) { Text("Cancel") }
            },
        )
    }

    if (showLicensesDialog) {
        AlertDialog(
            onDismissRequest = { showLicensesDialog = false },
            title = { Text("Open-Source Licenses") },
            text = {
                Text(
                    "• SadaTV (GPL-3.0)\n" +
                        "• Rust Core: rusqlite (MIT), reqwest (MIT/Apache-2.0), tokio (MIT), quick-xml (MIT), aes-gcm (MIT/Apache-2.0), UniFFI (MPL-2.0)\n" +
                        "• Android: Jetpack Compose & Material 3 (Apache-2.0), AndroidX Media3 / ExoPlayer (Apache-2.0), AndroidX Biometric & WorkManager (Apache-2.0), Coil (Apache-2.0), OkHttp (Apache-2.0)\n" +
                        "• Audio Decoder: Jellyfin Media3 FFmpeg Extension (GPL-3.0)",
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            confirmButton = {
                TextButton(onClick = { showLicensesDialog = false }) { Text("Close") }
            },
        )
    }
}

private enum class BackupMode { EXPORT, IMPORT }

@Composable
private fun PlaylistSettingsRow(
    playlist: PlaylistSummary,
    onRefresh: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    ElevatedCard(shape = RoundedCornerShape(16.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = playlist.name,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "${playlist.kind.name} • ${playlist.liveCount} live • ${playlist.movieCount} movies • ${playlist.seriesCount} series",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = onRefresh) {
                Icon(Icons.Rounded.Refresh, contentDescription = "Refresh playlist")
            }
            IconButton(onClick = onEdit) {
                Icon(Icons.Rounded.Edit, contentDescription = "Edit playlist")
            }
            IconButton(onClick = onDelete) {
                Icon(Icons.Rounded.Delete, contentDescription = "Delete playlist")
            }
        }
    }
}
