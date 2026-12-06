package app.navi.sadatv.feature.onboarding

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import app.navi.sadatv.core.ErrorSanitizer
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OnboardingScreen(
    uiState: OnboardingUiState,
    canNavigateBack: Boolean,
    onNavigateBack: () -> Unit,
    onAction: (OnboardingAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showPassword by rememberSaveable { mutableStateOf(false) }

    val m3uPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                runCatching {
                    SafFileImporter.copyUriToTempCache(
                        context = context,
                        uri = uri,
                        maxBytes = SafFileImporter.MAX_M3U_BYTES,
                        fallbackExtension = "m3u",
                    )
                }.onSuccess { copied ->
                    onAction(OnboardingAction.SelectM3uFile(copied.path, copied.displayName))
                }.onFailure { err ->
                    onAction(OnboardingAction.ReportFilePickerError(ErrorSanitizer.toUserMessage(err)))
                }
            }
        }
    }

    val xmltvPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                runCatching {
                    SafFileImporter.copyUriToTempCache(
                        context = context,
                        uri = uri,
                        maxBytes = SafFileImporter.MAX_XMLTV_BYTES,
                        fallbackExtension = "xml",
                    )
                }.onSuccess { copied ->
                    onAction(OnboardingAction.SelectXmltvFile(copied.path, copied.displayName))
                }.onFailure { err ->
                    onAction(OnboardingAction.ReportFilePickerError(ErrorSanitizer.toUserMessage(err)))
                }
            }
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = if (uiState.editingPlaylistId != null) "Edit Playlist" else "Add Source",
                    )
                },
                navigationIcon = {
                    if (canNavigateBack) {
                        IconButton(onClick = onNavigateBack) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = "Back",
                            )
                        }
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 1-Tap Demo HLS Hero Card
            ElevatedCard(
                colors = CardDefaults.elevatedCardColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                ),
                shape = MaterialTheme.shapes.large,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Bolt,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                        Text(
                            text = "Try Instantly with Demo HLS",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                    Text(
                        text = "Load curated public HTTPS sample streams in one tap to explore 120Hz Live TV, Player gestures, and PiP before adding your own provider.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.86f),
                    )
                    Button(
                        onClick = { onAction(OnboardingAction.LoadDemoHls) },
                        enabled = !uiState.isSubmitting && !uiState.isDemoLoading,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
                    ) {
                        if (uiState.isDemoLoading) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary,
                            )
                            Spacer(Modifier.width(10.dp))
                            Text("Loading Demo Streams...")
                        } else {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("1-Tap Demo HLS")
                        }
                    }
                }
            }

            // Sanitized Error Banner
            AnimatedVisibility(
                visible = uiState.errorBanner != null,
                enter = fadeIn(),
                exit = fadeOut(),
            ) {
                val message = uiState.errorBanner.orEmpty()
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                    ),
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ErrorOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                        )
                        Text(
                            text = message,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(onClick = { onAction(OnboardingAction.DismissError) }) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Dismiss error",
                                tint = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                    }
                }
            }

            // Source Type Segmented Selector
            Text(
                text = "Provider Type",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                val tabs = remember {
                    listOf(
                        OnboardingSourceTab.XTREAM to "Xtream",
                        OnboardingSourceTab.M3U to "M3U / File",
                        OnboardingSourceTab.STALKER to "Stalker",
                    )
                }
                tabs.forEachIndexed { index, (tab, label) ->
                    SegmentedButton(
                        selected = uiState.activeTab == tab,
                        onClick = { onAction(OnboardingAction.SelectTab(tab)) },
                        shape = SegmentedButtonDefaults.itemShape(index = index, count = tabs.size),
                        label = { Text(label) },
                    )
                }
            }

            // Playlist Name
            OutlinedTextField(
                value = uiState.playlistName,
                onValueChange = { onAction(OnboardingAction.UpdatePlaylistName(it)) },
                label = { Text("Playlist Name") },
                placeholder = { Text("Living Room IPTV") },
                leadingIcon = { Icon(Icons.Rounded.Tv, contentDescription = null) },
                isError = uiState.fieldErrors.playlistName != null,
                supportingText = uiState.fieldErrors.playlistName?.let { msg -> { Text(msg) } },
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Words,
                    imeAction = ImeAction.Next,
                ),
                modifier = Modifier.fillMaxWidth(),
            )

            // Source-specific fields
            when (uiState.activeTab) {
                OnboardingSourceTab.XTREAM -> {
                    OutlinedTextField(
                        value = uiState.serverUrl,
                        onValueChange = { onAction(OnboardingAction.UpdateServerUrl(it)) },
                        label = { Text("Server URL or get.php URL") },
                        placeholder = { Text("https://provider.example:8443") },
                        leadingIcon = { Icon(Icons.Rounded.Link, contentDescription = null) },
                        isError = uiState.fieldErrors.serverUrl != null,
                        supportingText = uiState.fieldErrors.serverUrl?.let { msg -> { Text(msg) } },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Next,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = uiState.username,
                        onValueChange = { onAction(OnboardingAction.UpdateUsername(it)) },
                        label = { Text("Username") },
                        leadingIcon = { Icon(Icons.Rounded.Key, contentDescription = null) },
                        isError = uiState.fieldErrors.username != null,
                        supportingText = uiState.fieldErrors.username?.let { msg -> { Text(msg) } },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = uiState.password,
                        onValueChange = { onAction(OnboardingAction.UpdatePassword(it)) },
                        label = { Text("Password") },
                        leadingIcon = { Icon(Icons.Rounded.Security, contentDescription = null) },
                        trailingIcon = {
                            IconButton(onClick = { showPassword = !showPassword }) {
                                Icon(
                                    imageVector = if (showPassword) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = if (showPassword) "Hide password" else "Show password",
                                )
                            }
                        },
                        visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                        isError = uiState.fieldErrors.password != null,
                        supportingText = uiState.fieldErrors.password?.let { msg -> { Text(msg) } },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Password,
                            imeAction = ImeAction.Next,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                OnboardingSourceTab.M3U -> {
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        SegmentedButton(
                            selected = uiState.m3uMode == M3uInputMode.URL,
                            onClick = { onAction(OnboardingAction.SelectM3uMode(M3uInputMode.URL)) },
                            shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                            label = { Text("Remote M3U URL") },
                        )
                        SegmentedButton(
                            selected = uiState.m3uMode == M3uInputMode.LOCAL_FILE,
                            onClick = { onAction(OnboardingAction.SelectM3uMode(M3uInputMode.LOCAL_FILE)) },
                            shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                            label = { Text("Local .m3u / .m3u8") },
                        )
                    }

                    if (uiState.m3uMode == M3uInputMode.URL) {
                        OutlinedTextField(
                            value = uiState.serverUrl,
                            onValueChange = { onAction(OnboardingAction.UpdateServerUrl(it)) },
                            label = { Text("Playlist M3U / M3U8 URL") },
                            placeholder = { Text("https://provider.example/playlist.m3u8") },
                            leadingIcon = { Icon(Icons.Rounded.Link, contentDescription = null) },
                            isError = uiState.fieldErrors.serverUrl != null,
                            supportingText = uiState.fieldErrors.serverUrl?.let { msg -> { Text(msg) } },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Uri,
                                imeAction = ImeAction.Next,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        LocalFileSelectorCard(
                            title = "M3U / M3U8 File",
                            selectedFileName = uiState.selectedM3uFileName,
                            errorText = uiState.fieldErrors.m3uFile,
                            onPick = {
                                m3uPicker.launch(
                                    arrayOf(
                                        "audio/x-mpegurl",
                                        "application/vnd.apple.mpegurl",
                                        "application/x-mpegurl",
                                        "text/plain",
                                        "*/*",
                                    ),
                                )
                            },
                            onClear = { onAction(OnboardingAction.ClearM3uFile) },
                        )
                    }
                }

                OnboardingSourceTab.STALKER -> {
                    OutlinedTextField(
                        value = uiState.serverUrl,
                        onValueChange = { onAction(OnboardingAction.UpdateServerUrl(it)) },
                        label = { Text("Stalker / MAG Portal URL") },
                        placeholder = { Text("https://portal.example/stalker_portal/c/") },
                        leadingIcon = { Icon(Icons.Rounded.Router, contentDescription = null) },
                        isError = uiState.fieldErrors.serverUrl != null,
                        supportingText = uiState.fieldErrors.serverUrl?.let { msg -> { Text(msg) } },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Next,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = uiState.stalkerMac,
                        onValueChange = { onAction(OnboardingAction.UpdateStalkerMac(it)) },
                        label = { Text("MAC Address") },
                        placeholder = { Text("00:1A:79:AA:BB:CC") },
                        leadingIcon = { Icon(Icons.Rounded.Key, contentDescription = null) },
                        isError = uiState.fieldErrors.stalkerMac != null,
                        supportingText = uiState.fieldErrors.stalkerMac?.let { msg -> { Text(msg) } },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Characters,
                            imeAction = ImeAction.Next,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            // Custom XMLTV EPG Section
            Text(
                text = "TV Guide (Custom XMLTV EPG)",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                val modes = remember {
                    listOf(
                        EpgInputMode.NONE to "Auto / None",
                        EpgInputMode.URL to "XMLTV URL",
                        EpgInputMode.LOCAL_FILE to ".xml / .gz",
                    )
                }
                modes.forEachIndexed { index, (mode, label) ->
                    SegmentedButton(
                        selected = uiState.epgMode == mode,
                        onClick = { onAction(OnboardingAction.SelectEpgMode(mode)) },
                        shape = SegmentedButtonDefaults.itemShape(index = index, count = modes.size),
                        label = { Text(label) },
                    )
                }
            }

            when (uiState.epgMode) {
                EpgInputMode.NONE -> Unit
                EpgInputMode.URL -> {
                    OutlinedTextField(
                        value = uiState.customEpgUrl,
                        onValueChange = { onAction(OnboardingAction.UpdateCustomEpgUrl(it)) },
                        label = { Text("Custom XMLTV EPG URL (.xml or .xml.gz)") },
                        placeholder = { Text("https://epg.example/guide.xml.gz") },
                        leadingIcon = { Icon(Icons.Rounded.Description, contentDescription = null) },
                        isError = uiState.fieldErrors.customEpgUrl != null,
                        supportingText = uiState.fieldErrors.customEpgUrl?.let { msg -> { Text(msg) } },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Done,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                EpgInputMode.LOCAL_FILE -> {
                    LocalFileSelectorCard(
                        title = "XMLTV Guide File (.xml / .xml.gz)",
                        selectedFileName = uiState.selectedXmltvFileName,
                        errorText = uiState.fieldErrors.xmltvFile,
                        onPick = {
                            xmltvPicker.launch(
                                arrayOf(
                                    "application/xml",
                                    "text/xml",
                                    "application/gzip",
                                    "application/x-gzip",
                                    "*/*",
                                ),
                            )
                        },
                        onClear = { onAction(OnboardingAction.ClearXmltvFile) },
                    )
                    if (uiState.existingPlaylists.isNotEmpty() && uiState.selectedXmltvFilePath != null) {
                        OutlinedButton(
                            onClick = {
                                val targetId = uiState.editingPlaylistId
                                    ?: uiState.existingPlaylists.first().id
                                onAction(OnboardingAction.ImportXmltvToExistingPlaylist(targetId))
                            },
                            enabled = !uiState.isSubmitting && !uiState.isDemoLoading,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Import XMLTV into ${uiState.existingPlaylists.first().name}")
                        }
                    }
                }
            }

            // Cleartext HTTP Toggle (enforced per-playlist by Rust reqwest + Kotlin OkHttp)
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                ),
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 12.dp),
                    ) {
                        Text(
                            text = "Allow Cleartext HTTP",
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Text(
                            text = "Disabled by default. Enable only if this provider serves unencrypted http:// endpoints or streams.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = uiState.allowCleartextHttp,
                        onCheckedChange = { onAction(OnboardingAction.SetAllowCleartextHttp(it)) },
                    )
                }
            }

            // Primary Submit CTA
            Button(
                onClick = { onAction(OnboardingAction.Submit) },
                enabled = !uiState.isSubmitting && !uiState.isDemoLoading,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp),
                shape = MaterialTheme.shapes.medium,
            ) {
                if (uiState.isSubmitting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                    Spacer(Modifier.width(12.dp))
                    Text("Encrypting & Importing...")
                } else {
                    Text("Save & Import Playlist")
                }
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun LocalFileSelectorCard(
    title: String,
    selectedFileName: String?,
    errorText: String?,
    onPick: () -> Unit,
    onClear: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        text = selectedFileName ?: "No file chosen (streamed safely via cache)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (selectedFileName != null) {
                    TextButton(onClick = onClear) {
                        Text("Clear")
                    }
                }
                FilledTonalButton(onClick = onPick) {
                    Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (selectedFileName == null) "Browse" else "Change")
                }
            }
            if (errorText != null) {
                Text(
                    text = errorText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}
