package app.navi.sadatv.feature.onboarding

import app.navi.sadatv.core.ErrorSanitizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import uniffi.tivi_core.PlaylistInput
import uniffi.tivi_core.PlaylistKind
import uniffi.tivi_core.PlaylistSummary
import uniffi.tivi_core.RefreshSummary
import uniffi.tivi_core.TiviEngine
import java.io.File
import java.net.URI

interface PlaylistOnboardingGateway {
    suspend fun upsertPlaylist(input: PlaylistInput): PlaylistSummary
    suspend fun refreshPlaylist(playlistId: String): RefreshSummary
    suspend fun refreshEpg(playlistId: String): RefreshSummary
    suspend fun importM3uText(playlistId: String, m3uContent: String): RefreshSummary
    suspend fun importM3uFile(playlistId: String, filePath: String): RefreshSummary
    suspend fun importXmltvFile(playlistId: String, filePath: String): UInt
    suspend fun listPlaylists(): List<PlaylistSummary>
}

class RustPlaylistOnboardingGateway(
    private val engine: TiviEngine,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : PlaylistOnboardingGateway {

    override suspend fun upsertPlaylist(input: PlaylistInput): PlaylistSummary =
        withContext(ioDispatcher) { engine.upsertPlaylist(input) }

    override suspend fun refreshPlaylist(playlistId: String): RefreshSummary =
        withContext(ioDispatcher) { engine.refreshPlaylist(playlistId) }

    override suspend fun refreshEpg(playlistId: String): RefreshSummary =
        withContext(ioDispatcher) { engine.refreshEpg(playlistId) }

    override suspend fun importM3uText(playlistId: String, m3uContent: String): RefreshSummary =
        withContext(ioDispatcher) { engine.importM3uText(playlistId, m3uContent) }

    override suspend fun importM3uFile(playlistId: String, filePath: String): RefreshSummary =
        withContext(ioDispatcher) { engine.importM3uFile(playlistId, filePath) }

    override suspend fun importXmltvFile(playlistId: String, filePath: String): UInt =
        withContext(ioDispatcher) { engine.importXmltvFile(playlistId, filePath) }

    override suspend fun listPlaylists(): List<PlaylistSummary> =
        withContext(ioDispatcher) { engine.listPlaylists() }
}

enum class OnboardingSourceTab {
    XTREAM,
    M3U,
    STALKER,
}

enum class M3uInputMode {
    URL,
    LOCAL_FILE,
}

enum class EpgInputMode {
    NONE,
    URL,
    LOCAL_FILE,
}

data class OnboardingFieldErrors(
    val playlistName: String? = null,
    val serverUrl: String? = null,
    val username: String? = null,
    val password: String? = null,
    val stalkerMac: String? = null,
    val m3uFile: String? = null,
    val customEpgUrl: String? = null,
    val xmltvFile: String? = null,
) {
    val hasErrors: Boolean
        get() = listOfNotNull(
            playlistName,
            serverUrl,
            username,
            password,
            stalkerMac,
            m3uFile,
            customEpgUrl,
            xmltvFile,
        ).isNotEmpty()
}

data class OnboardingSuccess(
    val playlistName: String,
    val liveCount: UInt,
    val movieCount: UInt,
    val seriesCount: UInt,
    val epgProgramCount: UInt,
)

data class OnboardingUiState(
    val activeTab: OnboardingSourceTab = OnboardingSourceTab.XTREAM,
    val editingPlaylistId: String? = null,
    val playlistName: String = "",
    val serverUrl: String = "",
    val username: String = "",
    val password: String = "",
    val stalkerMac: String = "",
    val m3uMode: M3uInputMode = M3uInputMode.URL,
    val selectedM3uFilePath: String? = null,
    val selectedM3uFileName: String? = null,
    val epgMode: EpgInputMode = EpgInputMode.NONE,
    val customEpgUrl: String = "",
    val selectedXmltvFilePath: String? = null,
    val selectedXmltvFileName: String? = null,
    val allowCleartextHttp: Boolean = false,
    val epgOffsetMinutes: Int = 0,
    val existingPlaylists: List<PlaylistSummary> = emptyList(),
    val isSubmitting: Boolean = false,
    val isDemoLoading: Boolean = false,
    val fieldErrors: OnboardingFieldErrors = OnboardingFieldErrors(),
    val errorBanner: String? = null,
    val successSummary: OnboardingSuccess? = null,
)

sealed interface OnboardingAction {
    data class SelectTab(val tab: OnboardingSourceTab) : OnboardingAction
    data class UpdatePlaylistName(val value: String) : OnboardingAction
    data class UpdateServerUrl(val value: String) : OnboardingAction
    data class UpdateUsername(val value: String) : OnboardingAction
    data class UpdatePassword(val value: String) : OnboardingAction
    data class UpdateStalkerMac(val value: String) : OnboardingAction
    data class SelectM3uMode(val mode: M3uInputMode) : OnboardingAction
    data class SelectM3uFile(val filePath: String, val displayName: String) : OnboardingAction
    data object ClearM3uFile : OnboardingAction
    data class SelectEpgMode(val mode: EpgInputMode) : OnboardingAction
    data class UpdateCustomEpgUrl(val value: String) : OnboardingAction
    data class SelectXmltvFile(val filePath: String, val displayName: String) : OnboardingAction
    data object ClearXmltvFile : OnboardingAction
    data class SetAllowCleartextHttp(val enabled: Boolean) : OnboardingAction
    data class SetEpgOffsetMinutes(val minutes: Int) : OnboardingAction
    data class ReportFilePickerError(val message: String) : OnboardingAction
    data object DismissError : OnboardingAction
    data object Submit : OnboardingAction
    data object LoadDemoHls : OnboardingAction
    data class ImportXmltvToExistingPlaylist(val playlistId: String) : OnboardingAction
}

sealed interface OnboardingEvent {
    data class Completed(val summary: OnboardingSuccess) : OnboardingEvent
}

class OnboardingViewModel(
    private val gateway: PlaylistOnboardingGateway,
    private val editingPlaylistId: String? = null,
    private val tempFileCleaner: (String) -> Unit = { path -> runCatching { File(path).delete() } },
    private val onPlaylistsChanged: suspend () -> Unit = {},
) : ViewModel() {

    private val _uiState = MutableStateFlow(OnboardingUiState(editingPlaylistId = editingPlaylistId))
    val uiState: StateFlow<OnboardingUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<OnboardingEvent>(extraBufferCapacity = 4)
    val events: SharedFlow<OnboardingEvent> = _events.asSharedFlow()

    init {
        loadExistingPlaylists()
    }

    fun onAction(action: OnboardingAction) {
        when (action) {
            is OnboardingAction.SelectTab -> _uiState.update {
                it.copy(
                    activeTab = action.tab,
                    fieldErrors = OnboardingFieldErrors(),
                    errorBanner = null,
                )
            }
            is OnboardingAction.UpdatePlaylistName -> _uiState.update {
                it.copy(
                    playlistName = action.value,
                    fieldErrors = it.fieldErrors.copy(playlistName = null),
                    errorBanner = null,
                )
            }
            is OnboardingAction.UpdateServerUrl -> _uiState.update {
                it.copy(
                    serverUrl = action.value,
                    fieldErrors = it.fieldErrors.copy(serverUrl = null),
                    errorBanner = null,
                )
            }
            is OnboardingAction.UpdateUsername -> _uiState.update {
                it.copy(
                    username = action.value,
                    fieldErrors = it.fieldErrors.copy(username = null),
                    errorBanner = null,
                )
            }
            is OnboardingAction.UpdatePassword -> _uiState.update {
                it.copy(
                    password = action.value,
                    fieldErrors = it.fieldErrors.copy(password = null),
                    errorBanner = null,
                )
            }
            is OnboardingAction.UpdateStalkerMac -> _uiState.update {
                it.copy(
                    stalkerMac = action.value,
                    fieldErrors = it.fieldErrors.copy(stalkerMac = null),
                    errorBanner = null,
                )
            }
            is OnboardingAction.SelectM3uMode -> _uiState.update {
                it.copy(
                    m3uMode = action.mode,
                    fieldErrors = it.fieldErrors.copy(serverUrl = null, m3uFile = null),
                    errorBanner = null,
                )
            }
            is OnboardingAction.SelectM3uFile -> {
                val previous = _uiState.value.selectedM3uFilePath
                if (previous != null && previous != action.filePath) {
                    tempFileCleaner(previous)
                }
                _uiState.update {
                    val suggestedName = if (it.playlistName.isBlank()) {
                        action.displayName.substringBeforeLast('.').ifBlank { "Local M3U" }
                    } else {
                        it.playlistName
                    }
                    it.copy(
                        m3uMode = M3uInputMode.LOCAL_FILE,
                        playlistName = suggestedName,
                        selectedM3uFilePath = action.filePath,
                        selectedM3uFileName = action.displayName,
                        fieldErrors = it.fieldErrors.copy(m3uFile = null, playlistName = null),
                        errorBanner = null,
                    )
                }
            }
            is OnboardingAction.ClearM3uFile -> {
                _uiState.value.selectedM3uFilePath?.let(tempFileCleaner)
                _uiState.update {
                    it.copy(
                        selectedM3uFilePath = null,
                        selectedM3uFileName = null,
                        fieldErrors = it.fieldErrors.copy(m3uFile = null),
                    )
                }
            }
            is OnboardingAction.SelectEpgMode -> _uiState.update {
                it.copy(
                    epgMode = action.mode,
                    fieldErrors = it.fieldErrors.copy(customEpgUrl = null, xmltvFile = null),
                    errorBanner = null,
                )
            }
            is OnboardingAction.UpdateCustomEpgUrl -> _uiState.update {
                it.copy(
                    customEpgUrl = action.value,
                    fieldErrors = it.fieldErrors.copy(customEpgUrl = null),
                    errorBanner = null,
                )
            }
            is OnboardingAction.SelectXmltvFile -> {
                val previous = _uiState.value.selectedXmltvFilePath
                if (previous != null && previous != action.filePath) {
                    tempFileCleaner(previous)
                }
                _uiState.update {
                    it.copy(
                        epgMode = EpgInputMode.LOCAL_FILE,
                        selectedXmltvFilePath = action.filePath,
                        selectedXmltvFileName = action.displayName,
                        fieldErrors = it.fieldErrors.copy(xmltvFile = null),
                        errorBanner = null,
                    )
                }
            }
            is OnboardingAction.ClearXmltvFile -> {
                _uiState.value.selectedXmltvFilePath?.let(tempFileCleaner)
                _uiState.update {
                    it.copy(
                        selectedXmltvFilePath = null,
                        selectedXmltvFileName = null,
                        fieldErrors = it.fieldErrors.copy(xmltvFile = null),
                    )
                }
            }
            is OnboardingAction.SetAllowCleartextHttp -> _uiState.update {
                it.copy(
                    allowCleartextHttp = action.enabled,
                    fieldErrors = it.fieldErrors.copy(serverUrl = null, customEpgUrl = null),
                    errorBanner = null,
                )
            }
            is OnboardingAction.SetEpgOffsetMinutes -> _uiState.update {
                it.copy(epgOffsetMinutes = action.minutes.coerceIn(-720, 720))
            }
            is OnboardingAction.ReportFilePickerError -> _uiState.update {
                it.copy(errorBanner = ErrorSanitizer.sanitizeRaw(action.message))
            }
            is OnboardingAction.DismissError -> _uiState.update {
                it.copy(errorBanner = null)
            }
            is OnboardingAction.Submit -> submitPlaylist()
            is OnboardingAction.LoadDemoHls -> loadDemoPlaylist()
            is OnboardingAction.ImportXmltvToExistingPlaylist -> importXmltvForPlaylist(action.playlistId)
        }
    }

    override fun onCleared() {
        _uiState.value.selectedM3uFilePath?.let(tempFileCleaner)
        _uiState.value.selectedXmltvFilePath?.let(tempFileCleaner)
        super.onCleared()
    }

    private fun loadExistingPlaylists() {
        viewModelScope.launch {
            runCatching { gateway.listPlaylists() }.onSuccess { list ->
                val editing = editingPlaylistId?.let { targetId -> list.firstOrNull { it.id == targetId } }
                _uiState.update { current ->
                    if (editing != null && current.playlistName.isBlank()) {
                        current.copy(
                            existingPlaylists = list,
                            activeTab = when (editing.kind) {
                                PlaylistKind.XTREAM -> OnboardingSourceTab.XTREAM
                                PlaylistKind.M3U -> OnboardingSourceTab.M3U
                                PlaylistKind.STALKER -> OnboardingSourceTab.STALKER
                            },
                            playlistName = editing.name,
                            allowCleartextHttp = editing.allowCleartextHttp,
                            epgOffsetMinutes = editing.epgOffsetMinutes,
                        )
                    } else {
                        current.copy(existingPlaylists = list)
                    }
                }
            }
        }
    }

    private fun submitPlaylist() {
        val state = _uiState.value
        if (state.isSubmitting || state.isDemoLoading) return

        val errors = validateState(state)
        if (errors.hasErrors) {
            _uiState.update { it.copy(fieldErrors = errors) }
            return
        }

        _uiState.update { it.copy(isSubmitting = true, errorBanner = null, fieldErrors = OnboardingFieldErrors()) }

        viewModelScope.launch {
            val m3uTempPath = state.selectedM3uFilePath
            val xmltvTempPath = state.selectedXmltvFilePath
            try {
                val input = buildPlaylistInput(state)
                val summary = gateway.upsertPlaylist(input)

                val refreshSummary = when {
                    state.activeTab == OnboardingSourceTab.M3U && state.m3uMode == M3uInputMode.LOCAL_FILE -> {
                        val filePath = requireNotNull(m3uTempPath)
                        gateway.importM3uFile(summary.id, filePath)
                    }
                    else -> gateway.refreshPlaylist(summary.id)
                }

                val epgCount = when (state.epgMode) {
                    EpgInputMode.NONE -> refreshSummary.epgProgramCount
                    EpgInputMode.URL -> gateway.refreshEpg(summary.id).epgProgramCount
                    EpgInputMode.LOCAL_FILE -> {
                        val xmlPath = requireNotNull(xmltvTempPath)
                        gateway.importXmltvFile(summary.id, xmlPath)
                    }
                }

                val success = OnboardingSuccess(
                    playlistName = summary.name,
                    liveCount = refreshSummary.liveCount,
                    movieCount = refreshSummary.movieCount,
                    seriesCount = refreshSummary.seriesCount,
                    epgProgramCount = epgCount,
                )
                onPlaylistsChanged()
                val updatedList = runCatching { gateway.listPlaylists() }.getOrDefault(_uiState.value.existingPlaylists)
                _uiState.update {
                    it.copy(
                        isSubmitting = false,
                        existingPlaylists = updatedList,
                        selectedM3uFilePath = null,
                        selectedM3uFileName = null,
                        selectedXmltvFilePath = null,
                        selectedXmltvFileName = null,
                        successSummary = success,
                    )
                }
                _events.emit(OnboardingEvent.Completed(success))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isSubmitting = false,
                        errorBanner = ErrorSanitizer.toUserMessage(t),
                    )
                }
            } finally {
                if (state.activeTab == OnboardingSourceTab.M3U && state.m3uMode == M3uInputMode.LOCAL_FILE && m3uTempPath != null) {
                    tempFileCleaner(m3uTempPath)
                }
                if (state.epgMode == EpgInputMode.LOCAL_FILE && xmltvTempPath != null) {
                    tempFileCleaner(xmltvTempPath)
                }
            }
        }
    }

    private fun importXmltvForPlaylist(playlistId: String) {
        val state = _uiState.value
        if (state.isSubmitting || state.isDemoLoading) return
        val xmltvPath = state.selectedXmltvFilePath
        if (xmltvPath.isNullOrBlank()) {
            _uiState.update {
                it.copy(
                    fieldErrors = it.fieldErrors.copy(xmltvFile = "Select an XMLTV (.xml or .xml.gz) file first"),
                )
            }
            return
        }

        _uiState.update { it.copy(isSubmitting = true, errorBanner = null) }
        viewModelScope.launch {
            try {
                val count = gateway.importXmltvFile(playlistId, xmltvPath)
                onPlaylistsChanged()
                val playlistName = state.existingPlaylists.firstOrNull { it.id == playlistId }?.name ?: "Playlist"
                val success = OnboardingSuccess(
                    playlistName = playlistName,
                    liveCount = 0u,
                    movieCount = 0u,
                    seriesCount = 0u,
                    epgProgramCount = count,
                )
                _uiState.update {
                    it.copy(
                        isSubmitting = false,
                        selectedXmltvFilePath = null,
                        selectedXmltvFileName = null,
                        successSummary = success,
                    )
                }
                _events.emit(OnboardingEvent.Completed(success))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isSubmitting = false,
                        errorBanner = ErrorSanitizer.toUserMessage(t),
                    )
                }
            } finally {
                tempFileCleaner(xmltvPath)
            }
        }
    }

    private fun loadDemoPlaylist() {
        val state = _uiState.value
        if (state.isSubmitting || state.isDemoLoading) return

        _uiState.update { it.copy(isDemoLoading = true, errorBanner = null) }
        viewModelScope.launch {
            try {
                val demoInput = PlaylistInput(
                    id = null,
                    name = DEMO_PLAYLIST_NAME,
                    kind = PlaylistKind.M3U,
                    serverUrl = DEMO_PLAYLIST_URL,
                    username = null,
                    password = null,
                    stalkerMac = null,
                    customEpgUrl = null,
                    userAgent = null,
                    epgOffsetMinutes = 0,
                    allowCleartextHttp = false,
                )
                val summary = gateway.upsertPlaylist(demoInput)
                val refresh = gateway.importM3uText(summary.id, DEMO_HLS_M3U)
                onPlaylistsChanged()
                val updatedList = runCatching { gateway.listPlaylists() }.getOrDefault(_uiState.value.existingPlaylists)
                val success = OnboardingSuccess(
                    playlistName = summary.name,
                    liveCount = refresh.liveCount,
                    movieCount = refresh.movieCount,
                    seriesCount = refresh.seriesCount,
                    epgProgramCount = refresh.epgProgramCount,
                )
                _uiState.update {
                    it.copy(
                        isDemoLoading = false,
                        existingPlaylists = updatedList,
                        successSummary = success,
                    )
                }
                _events.emit(OnboardingEvent.Completed(success))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isDemoLoading = false,
                        errorBanner = ErrorSanitizer.toUserMessage(t),
                    )
                }
            }
        }
    }

    private fun buildPlaylistInput(state: OnboardingUiState): PlaylistInput {
        val kind = when (state.activeTab) {
            OnboardingSourceTab.XTREAM -> PlaylistKind.XTREAM
            OnboardingSourceTab.M3U -> PlaylistKind.M3U
            OnboardingSourceTab.STALKER -> PlaylistKind.STALKER
        }
        val effectiveServerUrl = if (state.activeTab == OnboardingSourceTab.M3U && state.m3uMode == M3uInputMode.LOCAL_FILE) {
            LOCAL_M3U_PLACEHOLDER_URL
        } else {
            state.serverUrl.trim()
        }
        val effectiveCustomEpgUrl = if (state.epgMode == EpgInputMode.URL) {
            state.customEpgUrl.trim().takeIf { it.isNotEmpty() }
        } else {
            null
        }
        return PlaylistInput(
            id = state.editingPlaylistId,
            name = state.playlistName.trim(),
            kind = kind,
            serverUrl = effectiveServerUrl,
            username = if (state.activeTab == OnboardingSourceTab.XTREAM) {
                state.username.trim().takeIf { it.isNotEmpty() }
            } else {
                null
            },
            password = if (state.activeTab == OnboardingSourceTab.XTREAM) {
                state.password.trim().takeIf { it.isNotEmpty() }
            } else {
                null
            },
            stalkerMac = if (state.activeTab == OnboardingSourceTab.STALKER) {
                normalizeMac(state.stalkerMac)
            } else {
                null
            },
            customEpgUrl = effectiveCustomEpgUrl,
            userAgent = null,
            epgOffsetMinutes = state.epgOffsetMinutes,
            allowCleartextHttp = state.allowCleartextHttp,
        )
    }

    internal fun validateState(state: OnboardingUiState): OnboardingFieldErrors {
        val nameErr = if (state.playlistName.trim().isEmpty()) {
            "Enter a playlist name"
        } else {
            null
        }

        var serverUrlErr: String? = null
        var usernameErr: String? = null
        var passwordErr: String? = null
        var macErr: String? = null
        var m3uFileErr: String? = null

        when (state.activeTab) {
            OnboardingSourceTab.XTREAM -> {
                serverUrlErr = validateHttpUrl(
                    rawUrl = state.serverUrl,
                    allowCleartext = state.allowCleartextHttp,
                    fieldLabel = "Server URL",
                )
                val hasGetPhpCreds = hasGetPhpCredentials(state.serverUrl)
                if (!hasGetPhpCreds) {
                    if (state.username.trim().isEmpty()) {
                        usernameErr = "Username is required"
                    }
                    if (state.password.trim().isEmpty()) {
                        passwordErr = "Password is required"
                    }
                }
            }
            OnboardingSourceTab.M3U -> {
                when (state.m3uMode) {
                    M3uInputMode.URL -> {
                        serverUrlErr = validateHttpUrl(
                            rawUrl = state.serverUrl,
                            allowCleartext = state.allowCleartextHttp,
                            fieldLabel = "M3U URL",
                        )
                    }
                    M3uInputMode.LOCAL_FILE -> {
                        if (state.selectedM3uFilePath.isNullOrBlank()) {
                            m3uFileErr = "Choose a local .m3u or .m3u8 file"
                        }
                    }
                }
            }
            OnboardingSourceTab.STALKER -> {
                serverUrlErr = validateHttpUrl(
                    rawUrl = state.serverUrl,
                    allowCleartext = state.allowCleartextHttp,
                    fieldLabel = "Portal URL",
                )
                val normalized = normalizeMac(state.stalkerMac)
                if (normalized.isEmpty()) {
                    macErr = "MAC address is required (e.g. 00:1A:79:AA:BB:CC)"
                } else if (!MAC_REGEX.matches(normalized)) {
                    macErr = "Enter a valid MAC address (AA:BB:CC:DD:EE:FF)"
                }
            }
        }

        var customEpgErr: String? = null
        var xmltvFileErr: String? = null
        when (state.epgMode) {
            EpgInputMode.NONE -> Unit
            EpgInputMode.URL -> {
                customEpgErr = validateHttpUrl(
                    rawUrl = state.customEpgUrl,
                    allowCleartext = state.allowCleartextHttp,
                    fieldLabel = "XMLTV URL",
                )
            }
            EpgInputMode.LOCAL_FILE -> {
                if (state.selectedXmltvFilePath.isNullOrBlank()) {
                    xmltvFileErr = "Choose a local .xml or .xml.gz guide file"
                }
            }
        }

        return OnboardingFieldErrors(
            playlistName = nameErr,
            serverUrl = serverUrlErr,
            username = usernameErr,
            password = passwordErr,
            stalkerMac = macErr,
            m3uFile = m3uFileErr,
            customEpgUrl = customEpgErr,
            xmltvFile = xmltvFileErr,
        )
    }

    companion object {
        const val DEMO_PLAYLIST_NAME = "Demo HLS"
        const val DEMO_PLAYLIST_URL = "https://demo.sadatv.local/demo.m3u8"
        const val LOCAL_M3U_PLACEHOLDER_URL = "https://local.sadatv.local/playlist.m3u"

        private val MAC_REGEX = Regex("^([0-9A-F]{2}:){5}[0-9A-F]{2}$")

        val DEMO_HLS_M3U = """
            #EXTM3U
            #EXTINF:-1 tvg-id="demo.bbb" tvg-name="Big Buck Bunny (HLS)" group-title="Demo Live & Test",Big Buck Bunny (HLS)
            https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8
            #EXTINF:-1 tvg-id="demo.bipbop" tvg-name="Apple fMP4 Stream" group-title="Demo Live & Test",Apple fMP4 Test Stream
            https://devstreaming-cdn.apple.com/videos/streaming/examples/img_bipbop_adv_example_fmp4/master.m3u8
            #EXTINF:-1 tvg-id="demo.tos" tvg-name="Tears of Steel (4K HLS)" group-title="Demo Live & Test",Tears of Steel (HLS)
            https://demo.unified-streaming.com/k8s/features/stable/video/tears-of-steel/tears-of-steel.ism/.m3u8
            #EXTINF:-1 tvg-id="demo.angelone" tvg-name="Angel One (Shaka Demo)" group-title="Demo Live & Test",Angel One (HLS)
            https://storage.googleapis.com/shaka-demo-assets/angel-one-hls/hls.m3u8
        """.trimIndent()

        fun normalizeMac(raw: String): String {
            return raw.trim()
                .replace('-', ':')
                .uppercase()
        }

        fun hasGetPhpCredentials(rawUrl: String): Boolean {
            val trimmed = rawUrl.trim()
            val query = trimmed.substringAfter('?', "")
            if (query.isEmpty() || !trimmed.contains("get.php", ignoreCase = true)) {
                return false
            }
            val params = query.split('&')
                .mapNotNull { pair ->
                    val idx = pair.indexOf('=')
                    if (idx <= 0) null
                    else pair.substring(0, idx).lowercase() to pair.substring(idx + 1)
                }
                .toMap()
            return !params["username"].isNullOrBlank() && !params["password"].isNullOrBlank()
        }

        fun validateHttpUrl(
            rawUrl: String,
            allowCleartext: Boolean,
            fieldLabel: String,
        ): String? {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) {
                return "$fieldLabel is required"
            }
            if (trimmed.any { it.isWhitespace() }) {
                return "$fieldLabel cannot contain spaces"
            }
            val parsed = runCatching { URI(trimmed) }.getOrNull()
                ?: return "$fieldLabel is not a valid address"
            val scheme = parsed.scheme?.lowercase()
            if (scheme != "https" && scheme != "http") {
                return "$fieldLabel must use https:// or http://"
            }
            if (parsed.host.isNullOrBlank()) {
                return "$fieldLabel must include a valid host"
            }
            if (scheme == "http" && !allowCleartext) {
                return "Cleartext HTTP is blocked for $fieldLabel. Enable Allow Cleartext HTTP or use HTTPS."
            }
            return null
        }
    }
}
