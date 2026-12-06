package app.navi.sadatv.feature.downloads

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.navi.sadatv.core.downloads.DownloadSanitizer
import app.navi.sadatv.core.downloads.DownloadSyncExecutor
import app.navi.sadatv.core.downloads.DvrRuntimeRegistry
import app.navi.sadatv.core.downloads.DvrScheduler
import app.navi.sadatv.core.downloads.OfflineDownloadManager
import app.navi.sadatv.core.downloads.OfflineStorageGuard
import app.navi.sadatv.core.downloads.TiviEngineDownloadBridge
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
import uniffi.tivi_core.DownloadStatus
import uniffi.tivi_core.DownloadSyncRule
import uniffi.tivi_core.DownloadTaskItem
import uniffi.tivi_core.DvrJob
import uniffi.tivi_core.DvrStatus
import uniffi.tivi_core.TiviEngineInterface

enum class DownloadsHubTab(val label: String) {
    TRANSFERS("Active"),
    OFFLINE("Offline"),
    AUTO_SYNC("Auto-Sync"),
    DVR("DVR"),
}

data class StorageSummaryUi(
    val freeBytes: Long = 0L,
    val reserveBytes: Long = OfflineStorageGuard.DEFAULT_RESERVE_BYTES,
    val downloadsBytes: Long = 0L,
    val dvrBytes: Long = 0L,
)

data class DownloadsDvrUiState(
    val selectedTab: DownloadsHubTab = DownloadsHubTab.TRANSFERS,
    val isLoading: Boolean = true,
    val isSyncingRules: Boolean = false,
    val activeDownloads: List<DownloadTaskItem> = emptyList(),
    val completedDownloads: List<DownloadTaskItem> = emptyList(),
    val syncRules: List<DownloadSyncRule> = emptyList(),
    val dvrJobs: List<DvrJob> = emptyList(),
    val liveDvrBytes: Map<String, Long> = emptyMap(),
    val storage: StorageSummaryUi = StorageSummaryUi(),
    val errorMessage: String? = null,
)

sealed interface DownloadsDvrAction {
    data class SelectTab(val tab: DownloadsHubTab) : DownloadsDvrAction
    data object Refresh : DownloadsDvrAction
    data class PauseDownload(val taskId: String) : DownloadsDvrAction
    data class ResumeDownload(val taskId: String) : DownloadsDvrAction
    data class CancelOrDeleteDownload(val taskId: String) : DownloadsDvrAction
    data class PlayOfflineDownload(val item: DownloadTaskItem) : DownloadsDvrAction
    data class UpdateSyncRule(val rule: DownloadSyncRule) : DownloadsDvrAction
    data object RunAutoSyncNow : DownloadsDvrAction
    data class StopOrCancelDvr(val jobId: String) : DownloadsDvrAction
    data class DeleteDvr(val jobId: String) : DownloadsDvrAction
    data class PlayDvrRecording(val job: DvrJob) : DownloadsDvrAction
    data object DismissError : DownloadsDvrAction
}

sealed interface DownloadsDvrEffect {
    data class OpenOfflineDownload(val item: DownloadTaskItem) : DownloadsDvrEffect
    data class OpenDvrRecording(val job: DvrJob) : DownloadsDvrEffect
    data class ShowMessage(val message: String) : DownloadsDvrEffect
}

interface DownloadsDvrGateway {
    fun listDownloads(): List<DownloadTaskItem>
    fun listSyncRules(): List<DownloadSyncRule>
    fun upsertSyncRule(rule: DownloadSyncRule)
    fun listDvrJobs(): List<DvrJob>
    fun readStorageSummary(): StorageSummaryUi
    suspend fun pauseDownload(taskId: String)
    suspend fun resumeDownload(taskId: String)
    suspend fun deleteDownload(taskId: String)
    suspend fun runSeriesAutoSync(): Int
    suspend fun cancelDvr(jobId: String)
    suspend fun deleteDvr(jobId: String)
}

class AppDownloadsDvrGateway(
    private val engine: TiviEngineInterface,
    private val downloadManager: OfflineDownloadManager,
    private val dvrScheduler: DvrScheduler,
    private val storageGuard: OfflineStorageGuard,
) : DownloadsDvrGateway {
    override fun listDownloads(): List<DownloadTaskItem> = engine.listDownloads()
    override fun listSyncRules(): List<DownloadSyncRule> = engine.listDownloadSyncRules()
    override fun upsertSyncRule(rule: DownloadSyncRule) = engine.upsertDownloadSyncRule(rule)
    override fun listDvrJobs(): List<DvrJob> = dvrScheduler.listJobs()

    override fun readStorageSummary(): StorageSummaryUi {
        val check = storageGuard.checkForEngine(engine)
        val downloadsBytes = runCatching {
            engine.listDownloads()
                .filter { it.status == DownloadStatus.COMPLETED || it.status == DownloadStatus.DOWNLOADING }
                .sumOf { it.bytesDownloaded.coerceAtLeast(0L) }
        }.getOrDefault(0L)
        val dvrBytes = runCatching {
            engine.listDvrJobs()
                .filter { it.status == DvrStatus.COMPLETED || it.status == DvrStatus.RECORDING }
                .sumOf { it.bytesRecorded.coerceAtLeast(0L) }
        }.getOrDefault(0L)
        return StorageSummaryUi(
            freeBytes = check.availableBytes,
            reserveBytes = check.requiredReserveBytes,
            downloadsBytes = downloadsBytes,
            dvrBytes = dvrBytes,
        )
    }

    override suspend fun pauseDownload(taskId: String) {
        downloadManager.pauseDownload(taskId)
    }

    override suspend fun resumeDownload(taskId: String) {
        downloadManager.resumeDownload(taskId)
    }

    override suspend fun deleteDownload(taskId: String) {
        downloadManager.deleteDownload(taskId)
    }

    override suspend fun runSeriesAutoSync(): Int {
        val summary = DownloadSyncExecutor(
            engineBridge = TiviEngineDownloadBridge(engine),
            downloadManager = downloadManager,
            storageGuard = storageGuard,
        ).execute()
        return summary.queuedCount + summary.deletedCount
    }

    override suspend fun cancelDvr(jobId: String) {
        dvrScheduler.cancelRecording(jobId).getOrThrow()
    }

    override suspend fun deleteDvr(jobId: String) {
        dvrScheduler.deleteRecording(jobId).getOrThrow()
    }
}

class DownloadsDvrViewModel(
    private val gateway: DownloadsDvrGateway,
    private val liveDvrProgress: StateFlow<Map<String, Long>> = DvrRuntimeRegistry.activeRecordings,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    private val _uiState = MutableStateFlow(DownloadsDvrUiState())
    val uiState: StateFlow<DownloadsDvrUiState> = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<DownloadsDvrEffect>(extraBufferCapacity = 8)
    val effects: SharedFlow<DownloadsDvrEffect> = _effects.asSharedFlow()

    init {
        viewModelScope.launch {
            liveDvrProgress.collect { progressMap ->
                _uiState.update { it.copy(liveDvrBytes = progressMap) }
            }
        }
        refresh()
    }

    fun onAction(action: DownloadsDvrAction) {
        when (action) {
            is DownloadsDvrAction.SelectTab -> {
                _uiState.update { it.copy(selectedTab = action.tab) }
            }
            DownloadsDvrAction.Refresh -> refresh()
            is DownloadsDvrAction.PauseDownload -> runMutation("Download paused") {
                gateway.pauseDownload(action.taskId)
            }
            is DownloadsDvrAction.ResumeDownload -> runMutation("Download resumed") {
                gateway.resumeDownload(action.taskId)
            }
            is DownloadsDvrAction.CancelOrDeleteDownload -> runMutation("Download removed") {
                gateway.deleteDownload(action.taskId)
            }
            is DownloadsDvrAction.PlayOfflineDownload -> {
                if (action.item.status == DownloadStatus.COMPLETED && !action.item.localUri.isNullOrBlank()) {
                    _effects.tryEmit(DownloadsDvrEffect.OpenOfflineDownload(action.item))
                } else {
                    _effects.tryEmit(DownloadsDvrEffect.ShowMessage("Download is not ready for offline playback yet."))
                }
            }
            is DownloadsDvrAction.UpdateSyncRule -> runMutation("Series auto-sync updated") {
                gateway.upsertSyncRule(action.rule)
            }
            DownloadsDvrAction.RunAutoSyncNow -> runAutoSync()
            is DownloadsDvrAction.StopOrCancelDvr -> runMutation("DVR recording stopped") {
                gateway.cancelDvr(action.jobId)
            }
            is DownloadsDvrAction.DeleteDvr -> runMutation("DVR recording deleted") {
                gateway.deleteDvr(action.jobId)
            }
            is DownloadsDvrAction.PlayDvrRecording -> {
                if (action.job.status == DvrStatus.COMPLETED && !action.job.localUri.isNullOrBlank()) {
                    _effects.tryEmit(DownloadsDvrEffect.OpenDvrRecording(action.job))
                } else {
                    _effects.tryEmit(DownloadsDvrEffect.ShowMessage("Recording is not playable yet."))
                }
            }
            DownloadsDvrAction.DismissError -> {
                _uiState.update { it.copy(errorMessage = null) }
            }
        }
    }

    private fun refresh() {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, errorMessage = null) }
            runCatching {
                withContext(ioDispatcher) {
                    val downloads = gateway.listDownloads()
                    val active = downloads.filter { it.status != DownloadStatus.COMPLETED }
                    val completed = downloads.filter { it.status == DownloadStatus.COMPLETED }
                    val rules = gateway.listSyncRules()
                    val dvr = gateway.listDvrJobs()
                    val storage = gateway.readStorageSummary()
                    Snapshot(active, completed, rules, dvr, storage)
                }
            }.onSuccess { snap ->
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        activeDownloads = snap.active,
                        completedDownloads = snap.completed,
                        syncRules = snap.rules,
                        dvrJobs = snap.dvr,
                        storage = snap.storage,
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

    private fun runAutoSync() {
        viewModelScope.launch {
            _uiState.update { it.copy(isSyncingRules = true, errorMessage = null) }
            runCatching {
                withContext(ioDispatcher) { gateway.runSeriesAutoSync() }
            }.onSuccess { changes ->
                _uiState.update { it.copy(isSyncingRules = false) }
                val msg = if (changes > 0) {
                    "Auto-sync applied $changes episode action(s)."
                } else {
                    "Series auto-sync is up to date."
                }
                _effects.tryEmit(DownloadsDvrEffect.ShowMessage(msg))
                refresh()
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isSyncingRules = false,
                        errorMessage = DownloadSanitizer.sanitizeError(err),
                    )
                }
            }
        }
    }

    private fun runMutation(successMessage: String, block: suspend () -> Unit) {
        viewModelScope.launch {
            runCatching {
                withContext(ioDispatcher) { block() }
            }.onSuccess {
                _effects.tryEmit(DownloadsDvrEffect.ShowMessage(successMessage))
                refresh()
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        errorMessage = DownloadSanitizer.sanitizeError(err),
                    )
                }
            }
        }
    }

    private data class Snapshot(
        val active: List<DownloadTaskItem>,
        val completed: List<DownloadTaskItem>,
        val rules: List<DownloadSyncRule>,
        val dvr: List<DvrJob>,
        val storage: StorageSummaryUi,
    )
}
