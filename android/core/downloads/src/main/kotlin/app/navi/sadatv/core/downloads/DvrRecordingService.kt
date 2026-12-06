package app.navi.sadatv.core.downloads

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.navi.sadatv.core.player.CleartextBlockedException
import app.navi.sadatv.core.player.CleartextPolicyInterceptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import uniffi.tivi_core.DvrJob
import uniffi.tivi_core.DvrStatus
import uniffi.tivi_core.ResolvedPlaybackSource
import uniffi.tivi_core.StreamKind
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URI
import java.util.LinkedHashSet
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Runtime registry providing [DvrEngineBridge] and live recording progress to
 * [DvrRecordingService], [DvrRescheduleWorker], and UI ViewModels.
 */
object DvrRuntimeRegistry {
    @Volatile
    private var bridgeProvider: (() -> DvrEngineBridge)? = null

    @Volatile
    private var schedulerProvider: (() -> DvrScheduler)? = null

    private val _activeRecordings = MutableStateFlow<Map<String, Long>>(emptyMap())
    val activeRecordings: StateFlow<Map<String, Long>> = _activeRecordings.asStateFlow()

    fun register(
        bridgeProvider: () -> DvrEngineBridge,
        schedulerProvider: () -> DvrScheduler,
    ) {
        this.bridgeProvider = bridgeProvider
        this.schedulerProvider = schedulerProvider
    }

    fun getBridgeOrNull(): DvrEngineBridge? = runCatching { bridgeProvider?.invoke() }.getOrNull()

    fun getSchedulerOrNull(): DvrScheduler? = runCatching { schedulerProvider?.invoke() }.getOrNull()

    internal fun updateProgress(jobId: String, bytesRecorded: Long) {
        _activeRecordings.value = _activeRecordings.value + (jobId to bytesRecorded)
    }

    internal fun clearProgress(jobId: String) {
        _activeRecordings.value = _activeRecordings.value - jobId
    }
}

/**
 * Foreground service (`FOREGROUND_SERVICE_DATA_SYNC`) that captures live MPEG-TS
 * or HLS streams to local `.ts` files under `filesDir/dvr/`.
 *
 * Enforces:
 * - Configurable disk reserve check before start and every 64 MiB written
 * - Hard duration cap (`settings.dvrMaxDurationSecs`, capped at 4 hours)
 * - Sanitized notifications and errors (never displays URLs or credentials)
 */
class DvrRecordingService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureNotificationChannel()
        val action = intent?.action
        val jobId = intent?.getStringExtra(DvrReceiversContract.EXTRA_JOB_ID)

        when (action) {
            ACTION_STOP_RECORDING -> {
                if (jobId != null) {
                    activeJobs.remove(jobId)?.cancel()
                    DvrRuntimeRegistry.clearProgress(jobId)
                } else {
                    activeJobs.values.forEach { it.cancel() }
                    activeJobs.clear()
                }
                if (activeJobs.isEmpty()) {
                    releaseLocks()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
                return START_NOT_STICKY
            }

            ACTION_START_RECORDING -> {
                if (jobId.isNullOrBlank()) {
                    if (activeJobs.isEmpty()) stopSelf()
                    return START_NOT_STICKY
                }
                promoteToForeground("Preparing live recording…", jobId)
                acquireLocks()
                launchRecordingJob(jobId)
                return START_REDELIVER_INTENT
            }

            else -> {
                if (activeJobs.isEmpty()) stopSelf()
                return START_NOT_STICKY
            }
        }
    }

    override fun onDestroy() {
        activeJobs.values.forEach { it.cancel() }
        activeJobs.clear()
        releaseLocks()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun launchRecordingJob(jobId: String) {
        if (activeJobs.containsKey(jobId)) return

        val captureJob = serviceScope.launch {
            val bridge = DvrRuntimeRegistry.getBridgeOrNull()
            if (bridge == null) {
                finishJobIfIdle(jobId)
                return@launch
            }

            val dvrJob = runCatching {
                bridge.listDvrJobs().firstOrNull { it.id == jobId }
            }.getOrNull()

            if (dvrJob == null) {
                finishJobIfIdle(jobId)
                return@launch
            }

            val dvrDir = dvrDirectory(applicationContext)
            dvrDir.mkdirs()
            val outputFile = File(dvrDir, "${sanitizeFilename(jobId)}.ts")
            val localUri = outputFile.toURI().toString()
            val storageGuard = OfflineStorageGuard(dvrDir)

            var bytesWritten = 0L
            var lastCheckedAtBytes = 0L
            var lastDbSyncMs = 0L

            try {
                val settings = bridge.getAppSettings()
                val reserveBytes = settings.storageReserveBytes
                val preCheck = storageGuard.checkStorage(reserveBytes = reserveBytes)
                if (!preCheck.allowed) {
                    throw InsufficientStorageException(preCheck.message)
                }

                val nowTs = System.currentTimeMillis() / 1000L
                val maxDurationSecs = settings.dvrMaxDurationSecs.coerceIn(
                    DvrScheduler.MIN_DURATION_SECS,
                    DvrScheduler.HARD_MAX_DURATION_SECS,
                )
                val deadlineTs = minOf(dvrJob.endTs, nowTs + maxDurationSecs)
                if (deadlineTs <= nowTs) {
                    bridge.updateDvrStatus(
                        jobId = jobId,
                        status = DvrStatus.FAILED,
                        bytesRecorded = 0L,
                        localUri = null,
                        errorReason = "Scheduled recording window already ended",
                    )
                    return@launch
                }

                val source = bridge.resolvePlaybackSource(
                    streamId = dvrJob.channelId,
                    kind = StreamKind.LIVE,
                    includeHidden = true,
                )

                bridge.updateDvrStatus(
                    jobId = jobId,
                    status = DvrStatus.RECORDING,
                    bytesRecorded = 0L,
                    localUri = localUri,
                    errorReason = null,
                )
                DvrRuntimeRegistry.updateProgress(jobId, 0L)
                updateNotification("Recording ${dvrJob.title}", "0 B captured", jobId)

                val client = buildOkHttpClient(source)
                val onChunk: (Int) -> Unit = { count ->
                    bytesWritten += count
                    DvrRuntimeRegistry.updateProgress(jobId, bytesWritten)
                    if (bytesWritten - lastCheckedAtBytes >= STORAGE_CHECK_INTERVAL_BYTES) {
                        lastCheckedAtBytes = bytesWritten
                        val check = storageGuard.checkStorage(reserveBytes = reserveBytes)
                        if (!check.allowed) {
                            throw InsufficientStorageException(check.message)
                        }
                    }
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastDbSyncMs >= PROGRESS_PERSIST_INTERVAL_MS) {
                        lastDbSyncMs = nowMs
                        runCatching {
                            bridge.updateDvrStatus(
                                jobId = jobId,
                                status = DvrStatus.RECORDING,
                                bytesRecorded = bytesWritten,
                                localUri = localUri,
                                errorReason = null,
                            )
                        }
                        updateNotification(
                            "Recording ${dvrJob.title}",
                            "${OfflineStorageGuard.formatBytes(bytesWritten)} captured",
                            jobId,
                        )
                    }
                }

                FileOutputStream(outputFile, false).use { out ->
                    if (isHlsStream(source.uri)) {
                        captureHlsStream(
                            client = client,
                            source = source,
                            out = out,
                            deadlineTs = deadlineTs,
                            onBytesWritten = onChunk,
                        )
                    } else {
                        captureDirectStream(
                            client = client,
                            source = source,
                            out = out,
                            deadlineTs = deadlineTs,
                            onBytesWritten = onChunk,
                        )
                    }
                    out.flush()
                }

                finalizeRecordingSuccess(bridge, jobId, bytesWritten, outputFile, localUri)
            } catch (_: CancellationException) {
                finalizeRecordingCancelled(bridge, jobId, bytesWritten, outputFile, localUri)
            } catch (e: InsufficientStorageException) {
                finalizeRecordingStorageFloor(bridge, jobId, bytesWritten, outputFile, localUri, e.message)
            } catch (e: CleartextBlockedException) {
                cleanupEmptyFile(outputFile, bytesWritten)
                runCatching {
                    bridge.updateDvrStatus(
                        jobId = jobId,
                        status = DvrStatus.FAILED,
                        bytesRecorded = bytesWritten,
                        localUri = if (bytesWritten > 0L) localUri else null,
                        errorReason = "HTTP stream blocked by playlist security setting",
                    )
                }
            } catch (e: Exception) {
                val safeReason = DownloadSanitizer.sanitizeError(e)
                if (bytesWritten >= MIN_PLAYABLE_PARTIAL_BYTES) {
                    runCatching {
                        bridge.updateDvrStatus(
                            jobId = jobId,
                            status = DvrStatus.COMPLETED,
                            bytesRecorded = bytesWritten,
                            localUri = localUri,
                            errorReason = "Stopped early: $safeReason",
                        )
                    }
                } else {
                    cleanupEmptyFile(outputFile, 0L)
                    runCatching {
                        bridge.updateDvrStatus(
                            jobId = jobId,
                            status = DvrStatus.FAILED,
                            bytesRecorded = 0L,
                            localUri = null,
                            errorReason = safeReason,
                        )
                    }
                }
            } finally {
                finishJobIfIdle(jobId)
            }
        }

        activeJobs[jobId] = captureJob
    }

    private suspend fun captureDirectStream(
        client: OkHttpClient,
        source: ResolvedPlaybackSource,
        out: FileOutputStream,
        deadlineTs: Long,
        onBytesWritten: (Int) -> Unit,
    ) {
        val request = buildRequest(source.uri, source)
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("Stream returned HTTP ${response.code}")
            }
            val body = response.body ?: throw IOException("Empty live stream body")
            val buffer = ByteArray(IO_BUFFER_SIZE)
            body.byteStream().use { input ->
                while (serviceScope.isActive && (System.currentTimeMillis() / 1000L) < deadlineTs) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read > 0) {
                        out.write(buffer, 0, read)
                        onBytesWritten(read)
                    }
                }
            }
        }
    }

    private suspend fun captureHlsStream(
        client: OkHttpClient,
        source: ResolvedPlaybackSource,
        out: FileOutputStream,
        deadlineTs: Long,
        onBytesWritten: (Int) -> Unit,
    ) {
        var playlistUrl = source.uri
        val seenSegments = LinkedHashSet<String>()
        val buffer = ByteArray(IO_BUFFER_SIZE)

        while (serviceScope.isActive && (System.currentTimeMillis() / 1000L) < deadlineTs) {
            val playlistText = fetchText(client, playlistUrl, source)
            val lines = playlistText.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toList()

            // If master playlist, pick the first variant media playlist
            val variantUrl = findFirstVariantUrl(playlistUrl, lines)
            if (variantUrl != null) {
                playlistUrl = variantUrl
                continue
            }

            var targetDurationSecs = 4L
            val segmentUrls = mutableListOf<String>()
            for (line in lines) {
                if (line.startsWith("#EXT-X-TARGETDURATION:")) {
                    targetDurationSecs = line.substringAfter(":").trim().toLongOrNull()?.coerceIn(2L, 12L) ?: 4L
                } else if (!line.startsWith("#")) {
                    val resolved = resolveRelativeUrl(playlistUrl, line)
                    if (resolved != null) {
                        segmentUrls.add(resolved)
                    }
                }
            }

            var downloadedAny = false
            for (segmentUrl in segmentUrls) {
                if (!serviceScope.isActive || (System.currentTimeMillis() / 1000L) >= deadlineTs) break
                if (!seenSegments.add(segmentUrl)) continue
                if (seenSegments.size > MAX_SEEN_SEGMENTS) {
                    val first = seenSegments.firstOrNull()
                    if (first != null) seenSegments.remove(first)
                }
                client.newCall(buildRequest(segmentUrl, source)).execute().use { segResp ->
                    if (!segResp.isSuccessful) return@use
                    val body = segResp.body ?: return@use
                    body.byteStream().use { input ->
                        while (serviceScope.isActive && (System.currentTimeMillis() / 1000L) < deadlineTs) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (read > 0) {
                                out.write(buffer, 0, read)
                                onBytesWritten(read)
                                downloadedAny = true
                            }
                        }
                    }
                }
            }

            if (lines.any { it.startsWith("#EXT-X-ENDLIST") }) {
                break
            }
            val sleepMs = if (downloadedAny) (targetDurationSecs * 500L) else (targetDurationSecs * 1000L)
            delay(sleepMs.coerceIn(1_000L, 6_000L))
        }
    }

    private fun fetchText(
        client: OkHttpClient,
        url: String,
        source: ResolvedPlaybackSource,
    ): String {
        client.newCall(buildRequest(url, source)).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("Playlist returned HTTP ${response.code}")
            }
            return response.body?.string() ?: throw IOException("Empty playlist body")
        }
    }

    private fun buildOkHttpClient(source: ResolvedPlaybackSource): OkHttpClient {
        return OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .addInterceptor(CleartextPolicyInterceptor { source.allowCleartextHttp })
            .build()
    }

    private fun buildRequest(url: String, source: ResolvedPlaybackSource): Request {
        val builder = Request.Builder().url(url)
        val userAgent = source.userAgent?.takeIf { it.isNotBlank() } ?: DEFAULT_USER_AGENT
        builder.header("User-Agent", userAgent)
        val headersRaw = source.headersJson
        if (!headersRaw.isNullOrBlank()) {
            runCatching {
                val json = org.json.JSONObject(headersRaw)
                val keys = json.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = json.optString(k, "")
                    if (k.isNotBlank() && v.isNotBlank()) {
                        builder.header(k, v)
                    }
                }
            }
        }
        return builder.build()
    }

    private fun finalizeRecordingSuccess(
        bridge: DvrEngineBridge,
        jobId: String,
        bytesWritten: Long,
        outputFile: File,
        localUri: String,
    ) {
        if (bytesWritten > 0L) {
            runCatching {
                bridge.updateDvrStatus(
                    jobId = jobId,
                    status = DvrStatus.COMPLETED,
                    bytesRecorded = bytesWritten,
                    localUri = localUri,
                    errorReason = null,
                )
            }
        } else {
            cleanupEmptyFile(outputFile, 0L)
            runCatching {
                bridge.updateDvrStatus(
                    jobId = jobId,
                    status = DvrStatus.FAILED,
                    bytesRecorded = 0L,
                    localUri = null,
                    errorReason = "No stream data received",
                )
            }
        }
    }

    private fun finalizeRecordingCancelled(
        bridge: DvrEngineBridge,
        jobId: String,
        bytesWritten: Long,
        outputFile: File,
        localUri: String,
    ) {
        if (bytesWritten >= MIN_PLAYABLE_PARTIAL_BYTES) {
            runCatching {
                bridge.updateDvrStatus(
                    jobId = jobId,
                    status = DvrStatus.COMPLETED,
                    bytesRecorded = bytesWritten,
                    localUri = localUri,
                    errorReason = null,
                )
            }
        } else {
            cleanupEmptyFile(outputFile, 0L)
            runCatching {
                bridge.updateDvrStatus(
                    jobId = jobId,
                    status = DvrStatus.CANCELLED,
                    bytesRecorded = 0L,
                    localUri = null,
                    errorReason = null,
                )
            }
        }
    }

    private fun finalizeRecordingStorageFloor(
        bridge: DvrEngineBridge,
        jobId: String,
        bytesWritten: Long,
        outputFile: File,
        localUri: String,
        reason: String?,
    ) {
        if (bytesWritten >= MIN_PLAYABLE_PARTIAL_BYTES) {
            runCatching {
                bridge.updateDvrStatus(
                    jobId = jobId,
                    status = DvrStatus.COMPLETED,
                    bytesRecorded = bytesWritten,
                    localUri = localUri,
                    errorReason = reason ?: "Stopped at storage reserve floor",
                )
            }
        } else {
            cleanupEmptyFile(outputFile, 0L)
            runCatching {
                bridge.updateDvrStatus(
                    jobId = jobId,
                    status = DvrStatus.FAILED,
                    bytesRecorded = 0L,
                    localUri = null,
                    errorReason = reason ?: "Insufficient storage reserve",
                )
            }
        }
    }

    private fun cleanupEmptyFile(file: File, bytesWritten: Long) {
        if (bytesWritten <= 0L && file.exists()) {
            runCatching { file.delete() }
        }
    }

    private fun finishJobIfIdle(jobId: String) {
        activeJobs.remove(jobId)
        DvrRuntimeRegistry.clearProgress(jobId)
        if (activeJobs.isEmpty()) {
            releaseLocks()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun promoteToForeground(title: String, jobId: String) {
        val notification = buildNotification(title, "Starting live DVR…", jobId)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(title: String, text: String, jobId: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(title, text, jobId))
    }

    private fun buildNotification(title: String, text: String, jobId: String): Notification {
        val stopIntent = Intent(this, DvrRecordingService::class.java).apply {
            action = ACTION_STOP_RECORDING
            putExtra(DvrReceiversContract.EXTRA_JOB_ID, jobId)
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            STOP_ACTION_REQ_CODE,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopPendingIntent)
            .build()
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Live DVR Recordings",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Shows progress for active Live TV DVR recordings."
        }
        manager.createNotificationChannel(channel)
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SadaTV:DvrWakeLock").apply {
                setReferenceCounted(false)
                acquire(TimeUnit.HOURS.toMillis(4) + TimeUnit.MINUTES.toMillis(5))
            }
        }
        if (wifiLock == null) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wm != null) {
                val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(lockMode, "SadaTV:DvrWifiLock").apply {
                    setReferenceCounted(false)
                    runCatching { acquire() }
                }
            }
        }
    }

    private fun releaseLocks() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        wifiLock = null
    }

    companion object {
        const val ACTION_START_RECORDING = "app.navi.sadatv.action.DVR_START"
        const val ACTION_STOP_RECORDING = "app.navi.sadatv.action.DVR_STOP"
        private const val CHANNEL_ID = "sadatv_dvr"
        private const val NOTIFICATION_ID = 4202
        private const val STOP_ACTION_REQ_CODE = 4203
        private const val IO_BUFFER_SIZE = 64 * 1024
        private const val STORAGE_CHECK_INTERVAL_BYTES = 64L * 1024L * 1024L // 64 MiB
        private const val PROGRESS_PERSIST_INTERVAL_MS = 5_000L
        private const val MIN_PLAYABLE_PARTIAL_BYTES = 64L * 1024L
        private const val MAX_SEEN_SEGMENTS = 1024
        private const val DEFAULT_USER_AGENT = "SadaTV-DVR/1.0"

        fun dvrDirectory(context: Context): File = File(context.applicationContext.filesDir, "dvr")

        fun startRecording(context: Context, jobId: String) {
            val intent = Intent(context.applicationContext, DvrRecordingService::class.java).apply {
                action = ACTION_START_RECORDING
                putExtra(DvrReceiversContract.EXTRA_JOB_ID, jobId)
            }
            ContextCompat.startForegroundService(context.applicationContext, intent)
        }

        fun stopRecording(context: Context, jobId: String) {
            val intent = Intent(context.applicationContext, DvrRecordingService::class.java).apply {
                action = ACTION_STOP_RECORDING
                putExtra(DvrReceiversContract.EXTRA_JOB_ID, jobId)
            }
            runCatching { context.applicationContext.startService(intent) }
        }

        internal fun isHlsStream(url: String): Boolean {
            val lower = url.lowercase(Locale.US)
            return lower.contains(".m3u8") || lower.contains("format=m3u8")
        }

        internal fun findFirstVariantUrl(baseUrl: String, lines: List<String>): String? {
            for (i in lines.indices) {
                if (lines[i].startsWith("#EXT-X-STREAM-INF")) {
                    val next = lines.getOrNull(i + 1)
                    if (next != null && !next.startsWith("#")) {
                        return resolveRelativeUrl(baseUrl, next)
                    }
                }
            }
            return null
        }

        internal fun resolveRelativeUrl(baseUrl: String, candidate: String): String? {
            return runCatching {
                URI(baseUrl).resolve(candidate).toString()
            }.getOrNull()
        }

        private fun sanitizeFilename(raw: String): String {
            return raw.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)
        }
    }
}
