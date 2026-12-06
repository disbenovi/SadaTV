package app.navi.sadatv.core.downloads

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.DownloadService
import app.navi.sadatv.core.player.CleartextBlockedException
import app.navi.sadatv.core.player.CleartextPolicyInterceptor
import app.navi.sadatv.core.player.PlaybackSanitizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import uniffi.tivi_core.AppSettings
import uniffi.tivi_core.DownloadMediaKind
import uniffi.tivi_core.DownloadPlanAction
import uniffi.tivi_core.DownloadStatus
import uniffi.tivi_core.DownloadSyncRule
import uniffi.tivi_core.DownloadTaskItem
import uniffi.tivi_core.ResolvedPlaybackSource
import uniffi.tivi_core.StreamKind
import uniffi.tivi_core.TiviEngineInterface
import uniffi.tivi_core.TiviException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Bridge over [TiviEngineInterface] for offline download state persistence,
 * playback source resolution, settings, and series sync planning.
 */
interface DownloadEngineBridge {
    fun enqueueDownload(
        playlistId: String,
        streamId: String,
        kind: DownloadMediaKind,
    ): DownloadTaskItem

    fun updateDownloadProgress(
        taskId: String,
        status: DownloadStatus,
        bytesDownloaded: Long,
        totalBytes: Long?,
        localUri: String?,
        errorReason: String?,
        nowTs: Long,
    )

    fun deleteDownload(taskId: String): String?

    fun listDownloads(): List<DownloadTaskItem>

    fun resolvePlaybackSource(
        streamId: String,
        kind: StreamKind,
        includeHidden: Boolean,
    ): ResolvedPlaybackSource

    fun getAppSettings(): AppSettings

    fun computeDownloadSyncPlan(): List<DownloadPlanAction>

    fun listDownloadSyncRules(): List<DownloadSyncRule>
}

class TiviEngineDownloadBridge(
    private val engine: TiviEngineInterface,
) : DownloadEngineBridge {
    override fun enqueueDownload(
        playlistId: String,
        streamId: String,
        kind: DownloadMediaKind,
    ): DownloadTaskItem = engine.enqueueDownload(playlistId, streamId, kind)

    override fun updateDownloadProgress(
        taskId: String,
        status: DownloadStatus,
        bytesDownloaded: Long,
        totalBytes: Long?,
        localUri: String?,
        errorReason: String?,
        nowTs: Long,
    ) {
        engine.updateDownloadProgress(
            taskId = taskId,
            status = status,
            bytesDownloaded = bytesDownloaded,
            totalBytes = totalBytes,
            localUri = localUri,
            errorReason = errorReason,
            nowTs = nowTs,
        )
    }

    override fun deleteDownload(taskId: String): String? = engine.deleteDownload(taskId)

    override fun listDownloads(): List<DownloadTaskItem> = engine.listDownloads()

    override fun resolvePlaybackSource(
        streamId: String,
        kind: StreamKind,
        includeHidden: Boolean,
    ): ResolvedPlaybackSource = engine.resolvePlaybackSource(streamId, kind, includeHidden)

    override fun getAppSettings(): AppSettings = engine.getAppSettings()

    override fun computeDownloadSyncPlan(): List<DownloadPlanAction> = engine.computeDownloadSyncPlan()

    override fun listDownloadSyncRules(): List<DownloadSyncRule> = engine.listDownloadSyncRules()
}

interface AdaptiveDownloadListener {
    fun onAdaptiveStateChanged(
        taskId: String,
        status: DownloadStatus,
        bytesDownloaded: Long,
        totalBytes: Long?,
        errorReason: String?,
    )
}

/**
 * Abstraction over Media3 [DownloadManager] for adaptive HLS/DASH downloads
 * so [OfflineDownloadManager] can be unit-tested on JVM without Android `Looper`.
 */
interface AdaptiveDownloadBackend {
    fun setListener(listener: AdaptiveDownloadListener?)
    fun enqueue(taskId: String, source: ResolvedPlaybackSource, mimeType: String?)
    fun pause(taskId: String)
    fun resume(taskId: String)
    fun remove(taskId: String)
    fun pauseAll()
}

@OptIn(UnstableApi::class)
class Media3AdaptiveDownloadBackend(
    context: Context,
) : AdaptiveDownloadBackend {
    private val appContext = context.applicationContext
    private val runtime = DownloadsMedia3Runtime.getInstance(appContext)
    private val activeUris = ConcurrentHashMap<String, String>()

    @Volatile
    private var listener: AdaptiveDownloadListener? = null

    private val media3Listener = object : DownloadManager.Listener {
        override fun onDownloadChanged(
            downloadManager: DownloadManager,
            download: Download,
            finalException: Exception?,
        ) {
            val taskId = download.request.id
            val mappedStatus = when (download.state) {
                Download.STATE_QUEUED,
                Download.STATE_RESTARTING -> DownloadStatus.QUEUED
                Download.STATE_DOWNLOADING -> DownloadStatus.DOWNLOADING
                Download.STATE_STOPPED -> DownloadStatus.PAUSED
                Download.STATE_COMPLETED -> {
                    runtime.policyRegistry.unregister(taskId, activeUris.remove(taskId))
                    DownloadStatus.COMPLETED
                }
                Download.STATE_FAILED -> {
                    runtime.policyRegistry.unregister(taskId, activeUris.remove(taskId))
                    DownloadStatus.FAILED
                }
                Download.STATE_REMOVING -> return
                else -> DownloadStatus.QUEUED
            }
            val total = download.contentLength.takeIf { it > 0L }
            val error = if (mappedStatus == DownloadStatus.FAILED) {
                if (finalException != null) {
                    DownloadSanitizer.sanitizeError(finalException)
                } else {
                    "Adaptive download failed (code ${download.failureReason})"
                }
            } else {
                null
            }
            listener?.onAdaptiveStateChanged(
                taskId = taskId,
                status = mappedStatus,
                bytesDownloaded = download.bytesDownloaded.coerceAtLeast(0L),
                totalBytes = total,
                errorReason = error,
            )
        }

        override fun onDownloadRemoved(downloadManager: DownloadManager, download: Download) {
            val taskId = download.request.id
            runtime.policyRegistry.unregister(taskId, activeUris.remove(taskId))
            runCatching { runtime.simpleCache.removeResource(taskId) }
        }
    }

    init {
        runtime.downloadManager.addListener(media3Listener)
    }

    override fun setListener(listener: AdaptiveDownloadListener?) {
        this.listener = listener
    }

    override fun enqueue(taskId: String, source: ResolvedPlaybackSource, mimeType: String?) {
        activeUris[taskId] = source.uri
        runtime.policyRegistry.register(
            taskId = taskId,
            uri = source.uri,
            policy = DownloadNetworkPolicy(
                allowCleartextHttp = source.allowCleartextHttp,
                userAgent = source.userAgent,
                headers = PlaybackSanitizer.parseHeadersJson(source.headersJson),
            ),
        )
        val builder = DownloadRequest.Builder(taskId, Uri.parse(source.uri))
            .setCustomCacheKey(taskId)
        if (!mimeType.isNullOrBlank()) {
            builder.setMimeType(mimeType)
        }
        val request = builder.build()
        runCatching {
            DownloadService.sendAddDownload(
                appContext,
                VodDownloadService::class.java,
                request,
                Download.STOP_REASON_NONE,
                true,
            )
        }.onFailure {
            runtime.downloadManager.addDownload(request, Download.STOP_REASON_NONE)
        }
    }

    override fun pause(taskId: String) {
        runCatching {
            DownloadService.sendSetStopReason(
                appContext,
                VodDownloadService::class.java,
                taskId,
                STOP_REASON_USER_PAUSED,
                false,
            )
        }.onFailure {
            runtime.downloadManager.setStopReason(taskId, STOP_REASON_USER_PAUSED)
        }
    }

    override fun resume(taskId: String) {
        runCatching {
            DownloadService.sendSetStopReason(
                appContext,
                VodDownloadService::class.java,
                taskId,
                Download.STOP_REASON_NONE,
                true,
            )
            DownloadService.sendResumeDownloads(
                appContext,
                VodDownloadService::class.java,
                true,
            )
        }.onFailure {
            runtime.downloadManager.setStopReason(taskId, Download.STOP_REASON_NONE)
            runtime.downloadManager.resumeDownloads()
        }
    }

    override fun remove(taskId: String) {
        runtime.policyRegistry.unregister(taskId, activeUris.remove(taskId))
        runCatching {
            DownloadService.sendRemoveDownload(
                appContext,
                VodDownloadService::class.java,
                taskId,
                false,
            )
        }.onFailure {
            runtime.downloadManager.removeDownload(taskId)
        }
        runCatching { runtime.simpleCache.removeResource(taskId) }
    }

    override fun pauseAll() {
        runCatching {
            DownloadService.sendPauseDownloads(
                appContext,
                VodDownloadService::class.java,
                false,
            )
        }.onFailure {
            runtime.downloadManager.pauseDownloads()
        }
    }

    companion object {
        const val STOP_REASON_USER_PAUSED = 1
    }
}

class NoOpAdaptiveDownloadBackend : AdaptiveDownloadBackend {
    override fun setListener(listener: AdaptiveDownloadListener?) {}
    override fun enqueue(taskId: String, source: ResolvedPlaybackSource, mimeType: String?) {}
    override fun pause(taskId: String) {}
    override fun resume(taskId: String) {}
    override fun remove(taskId: String) {}
    override fun pauseAll() {}
}

class DownloadHttpException(
    val statusCode: Int,
) : IOException("Download failed (HTTP $statusCode)")

object DownloadSanitizer {
    private val urlRegex = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
    private val secretParamRegex = Regex(
        """(?i)\b(username|user|password|pass|pwd|token|auth|key|mac|sid)=([^&\s]+)"""
    )

    fun validateCleartext(uri: String, allowCleartextHttp: Boolean) {
        val trimmed = uri.trim().lowercase(Locale.US)
        if (trimmed.startsWith("http://") && !allowCleartextHttp) {
            throw CleartextBlockedException()
        }
    }

    fun sanitizeError(error: Throwable): String {
        return when (error) {
            is CleartextBlockedException,
            is TiviException.CleartextBlocked -> "Cleartext HTTP is disabled for this playlist"
            is InsufficientStorageException -> error.message ?: "Insufficient free storage"
            is DownloadHttpException -> "Download failed (HTTP ${error.statusCode})"
            is TiviException.HttpStatus -> "Download failed (HTTP ${error.statusCode})"
            is TiviException.Unauthorized -> "Item is hidden or locked"
            is TiviException.NotFound -> "Media item not found"
            else -> {
                val raw = error.message.orEmpty().trim()
                if (raw.isEmpty()) {
                    "Network download error"
                } else {
                    val noUrls = urlRegex.replace(raw, "[redacted-url]")
                    secretParamRegex.replace(noUrls, "$1=[redacted]").take(200)
                }
            }
        }
    }

    fun detectAdaptiveManifest(uri: String): Pair<Boolean, String?> {
        val cleanPath = runCatching {
            URI(uri.trim()).path.orEmpty().lowercase(Locale.US)
        }.getOrElse {
            uri.trim().substringBefore('?').substringBefore('#').lowercase(Locale.US)
        }
        return when {
            cleanPath.endsWith(".m3u8") || cleanPath.endsWith(".m3u") -> true to MimeTypes.APPLICATION_M3U8
            cleanPath.endsWith(".mpd") -> true to MimeTypes.APPLICATION_MPD
            cleanPath.endsWith(".ism/manifest") || cleanPath.endsWith(".isml/manifest") -> {
                true to MimeTypes.APPLICATION_SS
            }
            else -> false to null
        }
    }

    fun inferVideoExtension(uri: String): String {
        val cleanPath = runCatching {
            URI(uri.trim()).path.orEmpty().lowercase(Locale.US)
        }.getOrElse {
            uri.trim().substringBefore('?').substringBefore('#').lowercase(Locale.US)
        }
        val dotIndex = cleanPath.lastIndexOf('.')
        if (dotIndex != -1 && dotIndex + 1 < cleanPath.length) {
            val ext = cleanPath.substring(dotIndex + 1)
            if (ext in ALLOWED_EXTENSIONS) {
                return ext
            }
        }
        return "mp4"
    }

    fun parseContentRangeTotal(contentRange: String?): Long? {
        if (contentRange.isNullOrBlank()) return null
        val slashIndex = contentRange.lastIndexOf('/')
        if (slashIndex == -1 || slashIndex + 1 >= contentRange.length) return null
        val totalPart = contentRange.substring(slashIndex + 1).trim()
        return totalPart.toLongOrNull()?.takeIf { it > 0L }
    }

    private val ALLOWED_EXTENSIONS = setOf("mp4", "mkv", "ts", "mov", "avi", "webm", "m4v")
}

/**
 * Coordinates VOD offline downloads across Rust [TiviEngineInterface] state,
 * [OfflineStorageGuard], Media3 [DownloadManager] (HLS/DASH), and resumable
 * OkHttp HTTP Range downloads (direct MP4/MKV/TS).
 */
class OfflineDownloadManager(
    private val engineBridge: DownloadEngineBridge,
    private val storageGuard: OfflineStorageGuard,
    private val downloadsDir: File,
    private val adaptiveBackend: AdaptiveDownloadBackend = NoOpAdaptiveDownloadBackend(),
    private val baseHttpClient: OkHttpClient = defaultOkHttpClient(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockNowSecs: () -> Long = { System.currentTimeMillis() / 1000L },
    private val registerRuntime: Boolean = true,
) : AdaptiveDownloadListener {

    constructor(
        context: Context,
        engine: TiviEngineInterface,
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    ) : this(
        engineBridge = TiviEngineDownloadBridge(engine),
        storageGuard = OfflineStorageGuard(File(context.applicationContext.filesDir, VOD_DIR_NAME)),
        downloadsDir = File(context.applicationContext.filesDir, VOD_DIR_NAME),
        adaptiveBackend = Media3AdaptiveDownloadBackend(context.applicationContext),
        scope = scope,
    )

    private enum class StopReason {
        NONE,
        PAUSE,
        CANCEL,
    }

    private class ActiveDirectTask(
        val job: Job,
        val stopReason: AtomicReference<StopReason> = AtomicReference(StopReason.NONE),
        val activeCall: AtomicReference<Call?> = AtomicReference(null),
    )

    private val stateMutex = Mutex()
    private val activeDirectTasks = ConcurrentHashMap<String, ActiveDirectTask>()
    private val adaptiveTaskIds = ConcurrentHashMap.newKeySet<String>()

    private val _downloads = MutableStateFlow<List<DownloadTaskItem>>(emptyList())
    val downloads: StateFlow<List<DownloadTaskItem>> = _downloads.asStateFlow()

    init {
        downloadsDir.mkdirs()
        adaptiveBackend.setListener(this)
        if (registerRuntime) {
            OfflineDownloadRuntimeRegistry.registerManager(this)
        }
    }

    suspend fun refreshTasks(): List<DownloadTaskItem> = withContext(ioDispatcher) {
        val current = engineBridge.listDownloads()
        _downloads.value = current
        current
    }

    fun listDownloads(): List<DownloadTaskItem> = engineBridge.listDownloads().also {
        _downloads.value = it
    }

    suspend fun queueMovie(
        playlistId: String,
        movieId: String,
        includeHidden: Boolean = false,
    ): DownloadTaskItem = queueMedia(
        playlistId = playlistId,
        streamId = movieId,
        downloadKind = DownloadMediaKind.MOVIE,
        streamKind = StreamKind.MOVIE,
        includeHidden = includeHidden,
    )

    suspend fun queueEpisode(
        playlistId: String,
        episodeId: String,
        includeHidden: Boolean = false,
    ): DownloadTaskItem = queueMedia(
        playlistId = playlistId,
        streamId = episodeId,
        downloadKind = DownloadMediaKind.EPISODE,
        streamKind = StreamKind.EPISODE,
        includeHidden = includeHidden,
    )

    private suspend fun queueMedia(
        playlistId: String,
        streamId: String,
        downloadKind: DownloadMediaKind,
        streamKind: StreamKind,
        includeHidden: Boolean,
    ): DownloadTaskItem = withContext(ioDispatcher) {
        val source = engineBridge.resolvePlaybackSource(streamId, streamKind, includeHidden)
        if (source.isLocalOffline) {
            val existing = engineBridge.enqueueDownload(playlistId, streamId, downloadKind)
            refreshTasks()
            return@withContext existing
        }

        DownloadSanitizer.validateCleartext(source.uri, source.allowCleartextHttp)

        val storageCheck = storageGuard.checkStorage(reserveBytes = resolveReserveBytes())
        if (!storageCheck.allowed) {
            throw InsufficientStorageException(storageCheck.message)
        }

        val task = engineBridge.enqueueDownload(playlistId, streamId, downloadKind)
        refreshTasks()
        if (task.status != DownloadStatus.COMPLETED) {
            launchTask(task, source)
        }
        task
    }

    suspend fun pauseDownload(taskId: String) = withContext(ioDispatcher) {
        val direct = activeDirectTasks[taskId]
        if (direct != null) {
            direct.stopReason.set(StopReason.PAUSE)
            direct.activeCall.get()?.cancel()
            direct.job.cancel()
            direct.job.join()
        } else if (adaptiveTaskIds.contains(taskId)) {
            adaptiveBackend.pause(taskId)
            updateTaskStatusSafe(taskId, DownloadStatus.PAUSED)
        } else {
            val task = engineBridge.listDownloads().firstOrNull { it.id == taskId }
            if (task != null && task.status != DownloadStatus.COMPLETED) {
                val partLen = partialFile(taskId).takeIf { it.exists() }?.length() ?: task.bytesDownloaded
                engineBridge.updateDownloadProgress(
                    taskId = taskId,
                    status = DownloadStatus.PAUSED,
                    bytesDownloaded = partLen,
                    totalBytes = task.totalBytes,
                    localUri = null,
                    errorReason = null,
                    nowTs = clockNowSecs(),
                )
            }
        }
        refreshTasks()
    }

    suspend fun resumeDownload(
        taskId: String,
        includeHidden: Boolean = true,
    ) = withContext(ioDispatcher) {
        val task = engineBridge.listDownloads().firstOrNull { it.id == taskId }
            ?: throw TiviException.NotFound()
        if (task.status == DownloadStatus.COMPLETED) {
            refreshTasks()
            return@withContext
        }

        val storageCheck = storageGuard.checkStorage(reserveBytes = resolveReserveBytes())
        if (!storageCheck.allowed) {
            throw InsufficientStorageException(storageCheck.message)
        }

        val streamKind = when (task.kind) {
            DownloadMediaKind.MOVIE -> StreamKind.MOVIE
            DownloadMediaKind.EPISODE -> StreamKind.EPISODE
        }
        val source = engineBridge.resolvePlaybackSource(task.streamId, streamKind, includeHidden)
        DownloadSanitizer.validateCleartext(source.uri, source.allowCleartextHttp)

        val currentBytes = partialFile(taskId).takeIf { it.exists() }?.length() ?: task.bytesDownloaded
        engineBridge.updateDownloadProgress(
            taskId = taskId,
            status = DownloadStatus.QUEUED,
            bytesDownloaded = currentBytes,
            totalBytes = task.totalBytes,
            localUri = null,
            errorReason = null,
            nowTs = clockNowSecs(),
        )
        refreshTasks()
        launchTask(task, source)
    }

    suspend fun cancelDownload(taskId: String) {
        deleteDownload(taskId)
    }

    suspend fun deleteDownload(taskId: String) = withContext(ioDispatcher) {
        val direct = activeDirectTasks.remove(taskId)
        if (direct != null) {
            direct.stopReason.set(StopReason.CANCEL)
            direct.activeCall.get()?.cancel()
            direct.job.cancel()
            direct.job.join()
        }

        if (adaptiveTaskIds.remove(taskId)) {
            adaptiveBackend.remove(taskId)
        } else {
            // Ensure any persisted Media3 cache/index entry is cleaned up too.
            adaptiveBackend.remove(taskId)
        }

        val deletedLocalUri = runCatching { engineBridge.deleteDownload(taskId) }.getOrNull()
        cleanupLocalFiles(taskId, deletedLocalUri)
        refreshTasks()
    }

    fun pauseAllActive() {
        activeDirectTasks.values.forEach { handle ->
            handle.stopReason.compareAndSet(StopReason.NONE, StopReason.PAUSE)
            handle.activeCall.get()?.cancel()
            handle.job.cancel()
        }
        adaptiveBackend.pauseAll()
    }

    internal fun createSyncExecutor(isUnmeteredWifi: () -> Boolean): DownloadSyncExecutor {
        return DownloadSyncExecutor(
            engineBridge = engineBridge,
            downloadManager = this,
            storageGuard = storageGuard,
            isUnmeteredWifi = isUnmeteredWifi,
        )
    }

    internal suspend fun awaitActiveDownloads() {
        activeDirectTasks.values.toList().forEach { handle ->
            runCatching { handle.job.join() }
        }
    }

    override fun onAdaptiveStateChanged(
        taskId: String,
        status: DownloadStatus,
        bytesDownloaded: Long,
        totalBytes: Long?,
        errorReason: String?,
    ) {
        scope.launch(ioDispatcher) {
            val localUri = if (status == DownloadStatus.COMPLETED) {
                "cache://$taskId"
            } else {
                null
            }
            runCatching {
                engineBridge.updateDownloadProgress(
                    taskId = taskId,
                    status = status,
                    bytesDownloaded = bytesDownloaded,
                    totalBytes = totalBytes,
                    localUri = localUri,
                    errorReason = errorReason,
                    nowTs = clockNowSecs(),
                )
            }
            runCatching { refreshTasks() }
        }
    }

    private suspend fun launchTask(
        task: DownloadTaskItem,
        source: ResolvedPlaybackSource,
    ) = stateMutex.withLock {
        val (isAdaptive, mimeType) = DownloadSanitizer.detectAdaptiveManifest(source.uri)
        if (isAdaptive) {
            adaptiveTaskIds.add(task.id)
            adaptiveBackend.enqueue(task.id, source, mimeType)
            return@withLock
        }

        val existing = activeDirectTasks[task.id]
        if (existing != null && existing.job.isActive) {
            return@withLock
        }

        val stopRef = AtomicReference(StopReason.NONE)
        val callRef = AtomicReference<Call?>(null)
        lateinit var job: Job
        job = scope.launch(ioDispatcher) {
            runDirectHttpDownload(task, source, stopRef, callRef)
        }
        activeDirectTasks[task.id] = ActiveDirectTask(
            job = job,
            stopReason = stopRef,
            activeCall = callRef,
        )
        job.invokeOnCompletion {
            callRef.getAndSet(null)?.cancel()
            activeDirectTasks.remove(task.id)
        }
    }

    private suspend fun runDirectHttpDownload(
        task: DownloadTaskItem,
        source: ResolvedPlaybackSource,
        stopReason: AtomicReference<StopReason>,
        activeCallRef: AtomicReference<Call?>,
    ) {
        val partFile = partialFile(task.id)
        val ext = DownloadSanitizer.inferVideoExtension(source.uri)
        val finalFile = File(downloadsDir, "${task.id}.$ext")
        var totalBytes: Long? = task.totalBytes
        var downloadedBytes = if (partFile.exists()) partFile.length() else 0L

        try {
            DownloadSanitizer.validateCleartext(source.uri, source.allowCleartextHttp)
            val reserveBytes = resolveReserveBytes()
            val initialStorage = storageGuard.checkStorage(reserveBytes = reserveBytes)
            if (!initialStorage.allowed) {
                throw InsufficientStorageException(initialStorage.message)
            }

            downloadsDir.mkdirs()

            val headersMap = PlaybackSanitizer.parseHeadersJson(source.headersJson)
            val effectiveUa = source.userAgent?.takeIf { it.isNotBlank() } ?: DEFAULT_USER_AGENT
            val client = baseHttpClient.newBuilder()
                .addInterceptor(CleartextPolicyInterceptor { source.allowCleartextHttp })
                .addInterceptor { chain ->
                    val b = chain.request().newBuilder()
                        .header("User-Agent", effectiveUa)
                    headersMap.forEach { (k, v) -> b.header(k, v) }
                    chain.proceed(b.build())
                }
                .build()

            val requestBuilder = Request.Builder().url(source.uri)
            if (downloadedBytes > 0L) {
                requestBuilder.header("Range", "bytes=$downloadedBytes-")
            }

            val call = client.newCall(requestBuilder.build())
            activeCallRef.set(call)
            call.execute().use { response ->
                currentCoroutineContext().ensureActive()

                if (response.code == 416 && downloadedBytes > 0L) {
                    val rangeTotal = DownloadSanitizer.parseContentRangeTotal(response.header("Content-Range"))
                    if (rangeTotal != null && downloadedBytes >= rangeTotal) {
                        finalizeDirectFile(task.id, partFile, finalFile, downloadedBytes, rangeTotal)
                        return
                    }
                    // Restart from scratch if server rejected the stale partial offset.
                    partFile.delete()
                    downloadedBytes = 0L
                    throw IOException("Range offset mismatch, retry required")
                }

                if (!response.isSuccessful) {
                    throw DownloadHttpException(response.code)
                }

                val isPartialAppend = response.code == 206 && downloadedBytes > 0L
                if (!isPartialAppend) {
                    downloadedBytes = 0L
                }

                val body = response.body ?: throw IOException("Empty response body")
                val bodyLength = body.contentLength().takeIf { it > 0L }
                totalBytes = if (isPartialAppend) {
                    DownloadSanitizer.parseContentRangeTotal(response.header("Content-Range"))
                        ?: bodyLength?.let { downloadedBytes + it }
                        ?: totalBytes
                } else {
                    bodyLength ?: totalBytes
                }

                engineBridge.updateDownloadProgress(
                    taskId = task.id,
                    status = DownloadStatus.DOWNLOADING,
                    bytesDownloaded = downloadedBytes,
                    totalBytes = totalBytes,
                    localUri = null,
                    errorReason = null,
                    nowTs = clockNowSecs(),
                )
                refreshTasks()

                val buffer = ByteArray(IO_BUFFER_BYTES)
                var bytesSinceStorageCheck = 0L
                var bytesSinceProgressUpdate = 0L

                body.byteStream().use { input ->
                    FileOutputStream(partFile, isPartialAppend).use { output ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read == -1) break
                            if (read > 0) {
                                output.write(buffer, 0, read)
                                downloadedBytes += read
                                bytesSinceStorageCheck += read
                                bytesSinceProgressUpdate += read

                                if (bytesSinceStorageCheck >= STORAGE_CHECK_INTERVAL_BYTES) {
                                    bytesSinceStorageCheck = 0L
                                    val check = storageGuard.checkStorage(reserveBytes = reserveBytes)
                                    if (!check.allowed) {
                                        stopReason.compareAndSet(StopReason.NONE, StopReason.PAUSE)
                                        throw InsufficientStorageException(check.message)
                                    }
                                }

                                if (bytesSinceProgressUpdate >= PROGRESS_UPDATE_INTERVAL_BYTES) {
                                    bytesSinceProgressUpdate = 0L
                                    engineBridge.updateDownloadProgress(
                                        taskId = task.id,
                                        status = DownloadStatus.DOWNLOADING,
                                        bytesDownloaded = downloadedBytes,
                                        totalBytes = totalBytes,
                                        localUri = null,
                                        errorReason = null,
                                        nowTs = clockNowSecs(),
                                    )
                                }
                            }
                        }
                        output.flush()
                    }
                }
            }

            currentCoroutineContext().ensureActive()
            val expectedTotal = totalBytes
            if (expectedTotal != null && expectedTotal > 0L && downloadedBytes < expectedTotal) {
                throw IOException("Download ended before expected length")
            }
            finalizeDirectFile(
                taskId = task.id,
                partFile = partFile,
                finalFile = finalFile,
                downloadedBytes = downloadedBytes,
                totalBytes = totalBytes ?: downloadedBytes,
            )
        } catch (ce: CancellationException) {
            when (stopReason.get()) {
                StopReason.PAUSE -> {
                    val savedBytes = partFile.takeIf { it.exists() }?.length() ?: downloadedBytes
                    runCatching {
                        engineBridge.updateDownloadProgress(
                            taskId = task.id,
                            status = DownloadStatus.PAUSED,
                            bytesDownloaded = savedBytes,
                            totalBytes = totalBytes,
                            localUri = null,
                            errorReason = null,
                            nowTs = clockNowSecs(),
                        )
                    }
                }
                StopReason.CANCEL -> {
                    cleanupLocalFiles(task.id, null)
                }
                StopReason.NONE -> {
                    // Treat unexpected scope cancellation as a clean pause preserving .part.
                    val savedBytes = partFile.takeIf { it.exists() }?.length() ?: downloadedBytes
                    runCatching {
                        engineBridge.updateDownloadProgress(
                            taskId = task.id,
                            status = DownloadStatus.PAUSED,
                            bytesDownloaded = savedBytes,
                            totalBytes = totalBytes,
                            localUri = null,
                            errorReason = null,
                            nowTs = clockNowSecs(),
                        )
                    }
                }
            }
            throw ce
        } catch (ex: Throwable) {
            when (stopReason.get()) {
                StopReason.PAUSE -> {
                    val savedBytes = partFile.takeIf { it.exists() }?.length() ?: downloadedBytes
                    val reason = if (ex is InsufficientStorageException) {
                        DownloadSanitizer.sanitizeError(ex)
                    } else {
                        null
                    }
                    runCatching {
                        engineBridge.updateDownloadProgress(
                            taskId = task.id,
                            status = DownloadStatus.PAUSED,
                            bytesDownloaded = savedBytes,
                            totalBytes = totalBytes,
                            localUri = null,
                            errorReason = reason,
                            nowTs = clockNowSecs(),
                        )
                    }
                }
                StopReason.CANCEL -> {
                    cleanupLocalFiles(task.id, null)
                }
                StopReason.NONE -> {
                    val savedBytes = partFile.takeIf { it.exists() }?.length() ?: downloadedBytes
                    runCatching {
                        engineBridge.updateDownloadProgress(
                            taskId = task.id,
                            status = DownloadStatus.FAILED,
                            bytesDownloaded = savedBytes,
                            totalBytes = totalBytes,
                            localUri = null,
                            errorReason = DownloadSanitizer.sanitizeError(ex),
                            nowTs = clockNowSecs(),
                        )
                    }
                }
            }
            runCatching { refreshTasks() }
        }
    }

    private suspend fun finalizeDirectFile(
        taskId: String,
        partFile: File,
        finalFile: File,
        downloadedBytes: Long,
        totalBytes: Long,
    ) {
        if (finalFile.exists()) {
            finalFile.delete()
        }
        if (partFile.exists() && !partFile.renameTo(finalFile)) {
            partFile.copyTo(finalFile, overwrite = true)
            partFile.delete()
        }
        val finalSize = finalFile.takeIf { it.exists() }?.length() ?: downloadedBytes
        val localUri = "file://${finalFile.absolutePath}"
        engineBridge.updateDownloadProgress(
            taskId = taskId,
            status = DownloadStatus.COMPLETED,
            bytesDownloaded = finalSize,
            totalBytes = totalBytes.coerceAtLeast(finalSize),
            localUri = localUri,
            errorReason = null,
            nowTs = clockNowSecs(),
        )
        refreshTasks()
    }

    private fun updateTaskStatusSafe(taskId: String, status: DownloadStatus) {
        val task = engineBridge.listDownloads().firstOrNull { it.id == taskId } ?: return
        engineBridge.updateDownloadProgress(
            taskId = taskId,
            status = status,
            bytesDownloaded = task.bytesDownloaded,
            totalBytes = task.totalBytes,
            localUri = task.localUri,
            errorReason = null,
            nowTs = clockNowSecs(),
        )
    }

    private fun resolveReserveBytes(): Long {
        return runCatching { engineBridge.getAppSettings().storageReserveBytes }
            .getOrDefault(OfflineStorageGuard.DEFAULT_RESERVE_BYTES)
    }

    private fun partialFile(taskId: String): File = File(downloadsDir, "$taskId.part")

    private fun cleanupLocalFiles(taskId: String, returnedLocalUri: String?) {
        partialFile(taskId).takeIf { it.exists() }?.delete()
        downloadsDir.listFiles { file ->
            file.name == "$taskId.part" || file.name.startsWith("$taskId.")
        }?.forEach { it.delete() }

        if (!returnedLocalUri.isNullOrBlank() &&
            !returnedLocalUri.startsWith("cache://", ignoreCase = true)
        ) {
            val localPath = if (returnedLocalUri.startsWith("file://", ignoreCase = true)) {
                runCatching { File(URI(returnedLocalUri)) }.getOrNull()
            } else if (returnedLocalUri.startsWith("/")) {
                File(returnedLocalUri)
            } else {
                null
            }
            localPath?.takeIf { it.exists() }?.delete()
        }
    }

    companion object {
        private const val VOD_DIR_NAME = "offline_vod"
        private const val DEFAULT_USER_AGENT = "SadaTV/0.1.2"
        private const val IO_BUFFER_BYTES = 32 * 1024
        private const val PROGRESS_UPDATE_INTERVAL_BYTES = 256L * 1024L
        private const val STORAGE_CHECK_INTERVAL_BYTES = 16L * 1024L * 1024L

        fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }
}
