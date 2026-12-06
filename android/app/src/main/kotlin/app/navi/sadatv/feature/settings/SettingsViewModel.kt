package app.navi.sadatv.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.navi.sadatv.SadaTvApp
import app.navi.sadatv.core.downloads.DownloadSanitizer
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
import uniffi.tivi_core.AppSettings
import uniffi.tivi_core.BackupSummary
import uniffi.tivi_core.CategoryItem
import uniffi.tivi_core.CustomGroup
import uniffi.tivi_core.PlaylistSummary
import uniffi.tivi_core.StreamKind
import uniffi.tivi_core.TiviEngineInterface

data class SettingsUiState(
    val isLoading: Boolean = true,
    val isBusy: Boolean = false,
    val settings: AppSettings = SadaTvApp.defaultAppSettings(),
    val playlists: List<PlaylistSummary> = emptyList(),
    val customGroups: List<CustomGroup> = emptyList(),
    val categories: List<CategoryItem> = emptyList(),
    val hasPinConfigured: Boolean = false,
    val isUnlockedSession: Boolean = false,
    val errorMessage: String? = null,
)

sealed interface SettingsAction {
    data object Refresh : SettingsAction
    data class SetAmoledBlack(val enabled: Boolean) : SettingsAction
    data class SetBiometricLock(val enabled: Boolean) : SettingsAction
    data class SetStorageReserveBytes(val bytes: Long) : SettingsAction
    data class SetDvrMaxDurationSecs(val seconds: Long) : SettingsAction
    data class SetBufferRangeMs(val minMs: Int, val maxMs: Int) : SettingsAction
    data class RefreshPlaylist(val playlistId: String) : SettingsAction
    data class DeletePlaylist(val playlistId: String) : SettingsAction
    data class CreateCustomGroup(val name: String) : SettingsAction
    data class DeleteCustomGroup(val groupId: String) : SettingsAction
    data class SetCategoryHidden(val categoryId: String, val hidden: Boolean) : SettingsAction
    data class SetCategoryLocked(val categoryId: String, val locked: Boolean) : SettingsAction
    data class SetNewPin(val pin: String) : SettingsAction
    data class ClearPin(val oldPin: String?, val biometricAuthorized: Boolean) : SettingsAction
    data class VerifyPinForSession(val pin: String) : SettingsAction
    data object MarkBiometricSessionUnlocked : SettingsAction
    data object DismissError : SettingsAction
}

sealed interface SettingsEffect {
    data class ShowMessage(val message: String) : SettingsEffect
    data class PinVerificationResult(val success: Boolean) : SettingsEffect
}

interface SettingsGateway {
    fun getAppSettings(): AppSettings
    suspend fun updateAppSettings(settings: AppSettings)
    fun listPlaylists(): List<PlaylistSummary>
    suspend fun refreshPlaylist(playlistId: String)
    suspend fun deletePlaylist(playlistId: String)
    fun listCustomGroups(): List<CustomGroup>
    fun createCustomGroup(name: String): CustomGroup
    fun deleteCustomGroup(groupId: String)
    fun listAllCategories(): List<CategoryItem>
    fun setCategoryHidden(categoryId: String, hidden: Boolean)
    fun setCategoryLocked(categoryId: String, locked: Boolean)
    fun hasPinConfigured(): Boolean
    fun setPin(pin: String)
    fun clearPin(oldPin: String?, biometricAuthorized: Boolean)
    fun verifyPin(pin: String): Boolean
    fun exportBackup(passphrase: String, nowTs: Long): ByteArray
    fun importBackup(passphrase: String, payload: ByteArray): BackupSummary
}

class AppSettingsGateway(
    private val app: SadaTvApp,
    private val engine: TiviEngineInterface = app.engine,
) : SettingsGateway {
    override fun getAppSettings(): AppSettings = engine.getAppSettings()

    override suspend fun updateAppSettings(settings: AppSettings) {
        app.updateAppSettings(settings)
    }

    override fun listPlaylists(): List<PlaylistSummary> = engine.listPlaylists()

    override suspend fun refreshPlaylist(playlistId: String) {
        engine.refreshPlaylist(playlistId)
        app.refreshPlaylists()
    }

    override suspend fun deletePlaylist(playlistId: String) {
        engine.deletePlaylist(playlistId)
        app.refreshPlaylists()
    }

    override fun listCustomGroups(): List<CustomGroup> = engine.listCustomGroups(includeHidden = true)

    override fun createCustomGroup(name: String): CustomGroup = engine.createCustomGroup(name)

    override fun deleteCustomGroup(groupId: String) = engine.deleteCustomGroup(groupId)

    override fun listAllCategories(): List<CategoryItem> {
        val live = engine.listCategories(null, StreamKind.LIVE, true)
        val movies = engine.listCategories(null, StreamKind.MOVIE, true)
        val series = engine.listCategories(null, StreamKind.SERIES, true)
        return live + movies + series
    }

    override fun setCategoryHidden(categoryId: String, hidden: Boolean) =
        engine.setCategoryVisibility(categoryId, hidden)

    override fun setCategoryLocked(categoryId: String, locked: Boolean) =
        engine.setCategoryLock(categoryId, locked)

    override fun hasPinConfigured(): Boolean = engine.hasPinConfigured()

    override fun setPin(pin: String) = engine.setPin(pin)

    override fun clearPin(oldPin: String?, biometricAuthorized: Boolean) =
        engine.clearPin(oldPin, biometricAuthorized)

    override fun verifyPin(pin: String): Boolean = engine.verifyPin(pin)

    override fun exportBackup(passphrase: String, nowTs: Long): ByteArray =
        engine.exportBackup(passphrase, nowTs)

    override fun importBackup(passphrase: String, payload: ByteArray): BackupSummary =
        engine.importBackup(passphrase, payload)
}

class SettingsViewModel(
    private val gateway: SettingsGateway,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockEpochSeconds: () -> Long = { System.currentTimeMillis() / 1000L },
) : ViewModel() {

    private val _uiState = MutableStateFlow(SettingsUiState())
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<SettingsEffect>(extraBufferCapacity = 8)
    val effects: SharedFlow<SettingsEffect> = _effects.asSharedFlow()

    init {
        refresh()
    }

    fun onAction(action: SettingsAction) {
        when (action) {
            SettingsAction.Refresh -> refresh()
            is SettingsAction.SetAmoledBlack -> updateSettings("Theme updated") {
                it.copy(amoledBlack = action.enabled)
            }
            is SettingsAction.SetBiometricLock -> updateSettings("Biometric preference saved") {
                it.copy(biometricLockEnabled = action.enabled)
            }
            is SettingsAction.SetStorageReserveBytes -> updateSettings("Storage reserve updated") {
                it.copy(storageReserveBytes = action.bytes.coerceAtLeast(536_870_912L))
            }
            is SettingsAction.SetDvrMaxDurationSecs -> updateSettings("DVR duration cap updated") {
                it.copy(dvrMaxDurationSecs = action.seconds.coerceIn(1_800L, 14_400L))
            }
            is SettingsAction.SetBufferRangeMs -> updateSettings("Playback buffers updated") {
                it.copy(
                    bufferMinMs = action.minMs.coerceIn(2_500, 30_000),
                    bufferMaxMs = action.maxMs.coerceIn(10_000, 120_000),
                )
            }
            is SettingsAction.RefreshPlaylist -> runTask("Playlist refreshed") {
                gateway.refreshPlaylist(action.playlistId)
            }
            is SettingsAction.DeletePlaylist -> runTask("Playlist deleted") {
                gateway.deletePlaylist(action.playlistId)
            }
            is SettingsAction.CreateCustomGroup -> runTask("Custom group created") {
                gateway.createCustomGroup(action.name)
            }
            is SettingsAction.DeleteCustomGroup -> runTask("Custom group removed") {
                gateway.deleteCustomGroup(action.groupId)
            }
            is SettingsAction.SetCategoryHidden -> runTask(
                if (action.hidden) "Category hidden" else "Category visible",
            ) {
                gateway.setCategoryHidden(action.categoryId, action.hidden)
            }
            is SettingsAction.SetCategoryLocked -> runTask(
                if (action.locked) "Category locked" else "Category unlocked",
            ) {
                gateway.setCategoryLocked(action.categoryId, action.locked)
            }
            is SettingsAction.SetNewPin -> runTask("PIN saved") {
                gateway.setPin(action.pin)
            }
            is SettingsAction.ClearPin -> runTask("PIN cleared") {
                gateway.clearPin(action.oldPin, action.biometricAuthorized)
            }
            is SettingsAction.VerifyPinForSession -> {
                viewModelScope.launch {
                    val ok = runCatching {
                        withContext(ioDispatcher) { gateway.verifyPin(action.pin) }
                    }.getOrDefault(false)
                    if (ok) {
                        _uiState.update { it.copy(isUnlockedSession = true) }
                    }
                    _effects.tryEmit(SettingsEffect.PinVerificationResult(ok))
                }
            }
            SettingsAction.MarkBiometricSessionUnlocked -> {
                _uiState.update { it.copy(isUnlockedSession = true) }
                _effects.tryEmit(SettingsEffect.PinVerificationResult(true))
            }
            SettingsAction.DismissError -> _uiState.update { it.copy(errorMessage = null) }
        }
    }

    suspend fun exportEncryptedBackup(passphrase: String): Result<ByteArray> = runCatching {
        withContext(ioDispatcher) {
            gateway.exportBackup(passphrase, clockEpochSeconds())
        }
    }

    suspend fun importEncryptedBackup(passphrase: String, payload: ByteArray): Result<BackupSummary> = runCatching {
        val summary = withContext(ioDispatcher) {
            gateway.importBackup(passphrase, payload)
        }
        refresh()
        summary
    }

    private fun updateSettings(message: String, transform: (AppSettings) -> AppSettings) {
        viewModelScope.launch {
            val next = transform(_uiState.value.settings)
            runCatching {
                withContext(ioDispatcher) { gateway.updateAppSettings(next) }
            }.onSuccess {
                _uiState.update { it.copy(settings = next) }
                _effects.tryEmit(SettingsEffect.ShowMessage(message))
            }.onFailure { err ->
                _uiState.update { it.copy(errorMessage = DownloadSanitizer.sanitizeError(err)) }
            }
        }
    }

    private fun runTask(message: String, block: suspend () -> Unit) {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, errorMessage = null) }
            runCatching {
                withContext(ioDispatcher) { block() }
            }.onSuccess {
                _uiState.update { it.copy(isBusy = false) }
                _effects.tryEmit(SettingsEffect.ShowMessage(message))
                refresh()
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        errorMessage = DownloadSanitizer.sanitizeError(err),
                    )
                }
            }
        }
    }

    private fun refresh() {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, errorMessage = null) }
            runCatching {
                withContext(ioDispatcher) {
                    Snapshot(
                        settings = gateway.getAppSettings(),
                        playlists = gateway.listPlaylists(),
                        customGroups = gateway.listCustomGroups(),
                        categories = gateway.listAllCategories(),
                        hasPin = gateway.hasPinConfigured(),
                    )
                }
            }.onSuccess { snap ->
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        settings = snap.settings,
                        playlists = snap.playlists,
                        customGroups = snap.customGroups,
                        categories = snap.categories,
                        hasPinConfigured = snap.hasPin,
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        errorMessage = DownloadSanitizer.sanitizeError(err),
                    )
                }
            }
        }
    }

    private data class Snapshot(
        val settings: AppSettings,
        val playlists: List<PlaylistSummary>,
        val customGroups: List<CustomGroup>,
        val categories: List<CategoryItem>,
        val hasPin: Boolean,
    )
}
