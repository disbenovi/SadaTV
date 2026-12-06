package app.navi.sadatv.core.downloads

import app.navi.sadatv.core.player.CleartextBlockedException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.Connection
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import okio.source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import uniffi.tivi_core.AppSettings
import uniffi.tivi_core.DownloadMediaKind
import uniffi.tivi_core.DownloadPlanAction
import uniffi.tivi_core.DownloadStatus
import uniffi.tivi_core.DownloadSyncRule
import uniffi.tivi_core.DownloadTaskItem
import uniffi.tivi_core.ResolvedPlaybackSource
import uniffi.tivi_core.StreamKind
import uniffi.tivi_core.TiviException
import java.io.File
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class VodDownloadsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `storage guard refuses downloads below reserve and allows at or above reserve`() = runTest {
        val dir = tempFolder.newFolder("vod_guard")
        var freeBytes = 2_000_000_000L
        val reserve = OfflineStorageGuard.DEFAULT_RESERVE_BYTES // 2_147_483_648L
        val guard = OfflineStorageGuard(
            targetDirectory = dir,
            spaceReader = StorageSpaceReader { freeBytes },
        )

        val denied = guard.checkStorage(reserveBytes = reserve)
        assertFalse(denied.allowed)
        assertEquals(2_000_000_000L, denied.availableBytes)
        assertEquals(reserve, denied.requiredReserveBytes)

        freeBytes = reserve
        val exactBoundary = guard.checkStorage(reserveBytes = reserve)
        assertTrue(exactBoundary.allowed)

        val deniedWithAdditional = guard.checkStorage(
            reserveBytes = reserve,
            additionalRequiredBytes = 1024L,
        )
        assertFalse(deniedWithAdditional.allowed)

        freeBytes = reserve + 500_000_000L
        val allowed = guard.checkStorage(
            reserveBytes = reserve,
            additionalRequiredBytes = 100_000_000L,
        )
        assertTrue(allowed.allowed)

        // Verify OfflineDownloadManager refuses queueing when storage is below reserve.
        val engine = FakeDownloadEngineBridge(
            sources = mapOf(
                "movie-low-disk" to testPlaybackSource(
                    streamId = "movie-low-disk",
                    kind = StreamKind.MOVIE,
                    uri = "https://cdn.example.com/movie.mp4",
                ),
            ),
            appSettings = defaultSettings(storageReserveBytes = reserve),
        )
        val lowSpaceGuard = OfflineStorageGuard(
            targetDirectory = dir,
            spaceReader = StorageSpaceReader { 1_000_000_000L },
        )
        val manager = OfflineDownloadManager(
            engineBridge = engine,
            storageGuard = lowSpaceGuard,
            downloadsDir = dir,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            registerRuntime = false,
        )
        try {
            manager.queueMovie("pl-1", "movie-low-disk")
            fail("Expected InsufficientStorageException")
        } catch (_: InsufficientStorageException) {
            assertTrue(engine.listDownloads().isEmpty())
        }
    }

    @Test
    fun `queue pause resume with range and delete clean up partial and completed files`() = runTest {
        val dir = tempFolder.newFolder("vod_lifecycle")
        val fullPayload = ByteArray(64 * 1024) { index -> (index % 251).toByte() }
        val firstChunkWrittenLatch = CountDownLatch(1)
        val allowSecondRead = CountDownLatch(1)
        val observedRangeHeaders = mutableListOf<String?>()
        val requestCount = AtomicInteger(0)

        val fakeTransport = Interceptor { chain ->
            val req = chain.request()
            val rangeHeader = req.header("Range")
            observedRangeHeaders += rangeHeader
            val callIndex = requestCount.incrementAndGet()

            if (callIndex == 1 && rangeHeader == null) {
                // First request emits 16 KiB then blocks so test can deterministically pause mid-flight.
                val firstPart = fullPayload.copyOfRange(0, 16 * 1024)
                val body = object : okhttp3.ResponseBody() {
                    override fun contentType() = "video/mp4".toMediaType()
                    override fun contentLength() = fullPayload.size.toLong()
                    override fun source(): BufferedSource {
                        val stream = object : InputStream() {
                            private var pos = 0
                            override fun read(): Int {
                                val single = ByteArray(1)
                                val n = read(single, 0, 1)
                                return if (n <= 0) -1 else single[0].toInt() and 0xFF
                            }

                            override fun read(b: ByteArray, off: Int, len: Int): Int {
                                if (pos < firstPart.size) {
                                    val count = minOf(len, firstPart.size - pos)
                                    System.arraycopy(firstPart, pos, b, off, count)
                                    pos += count
                                    if (pos >= firstPart.size) {
                                        firstChunkWrittenLatch.countDown()
                                    }
                                    return count
                                }
                                while (!chain.call().isCanceled()) {
                                    if (allowSecondRead.await(10, TimeUnit.MILLISECONDS)) {
                                        return -1
                                    }
                                }
                                throw java.io.IOException("Canceled")
                            }
                        }
                        return stream.source().buffer()
                    }
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body)
                    .build()
            } else {
                val offset = rangeHeader
                    ?.removePrefix("bytes=")
                    ?.substringBefore('-')
                    ?.toIntOrNull()
                    ?: 0
                val remaining = fullPayload.copyOfRange(offset, fullPayload.size)
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(206)
                    .message("Partial Content")
                    .header("Content-Range", "bytes $offset-${fullPayload.size - 1}/${fullPayload.size}")
                    .body(remaining.toResponseBody("video/mp4".toMediaType()))
                    .build()
            }
        }

        val engine = FakeDownloadEngineBridge(
            sources = mapOf(
                "movie-1" to testPlaybackSource(
                    streamId = "movie-1",
                    kind = StreamKind.MOVIE,
                    uri = "https://cdn.example.com/movies/feature.mp4",
                ),
            ),
        )
        val manager = OfflineDownloadManager(
            engineBridge = engine,
            storageGuard = OfflineStorageGuard(dir, StorageSpaceReader { 10_000_000_000L }),
            downloadsDir = dir,
            baseHttpClient = OkHttpClient.Builder().addInterceptor(fakeTransport).build(),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            registerRuntime = false,
        )

        val queued = manager.queueMovie("pl-1", "movie-1")
        assertTrue(firstChunkWrittenLatch.await(5, TimeUnit.SECONDS))
        val partFile = File(dir, "${queued.id}.part")
        waitUntil { partFile.exists() && partFile.length() >= 16 * 1024L }

        manager.pauseDownload(queued.id)
        allowSecondRead.countDown()

        val pausedTask = engine.listDownloads().single { it.id == queued.id }
        assertEquals(DownloadStatus.PAUSED, pausedTask.status)
        assertTrue("Expected .part file to exist while paused", partFile.exists())
        assertTrue(partFile.length() >= 16 * 1024L)

        // Resume via HTTP Range request and verify completion.
        manager.resumeDownload(queued.id)
        manager.awaitActiveDownloads()

        val completedTask = engine.listDownloads().single { it.id == queued.id }
        assertEquals(DownloadStatus.COMPLETED, completedTask.status)
        assertEquals(fullPayload.size.toLong(), completedTask.bytesDownloaded)
        assertNotNull(completedTask.localUri)
        assertTrue(completedTask.localUri!!.startsWith("file://"))
        assertTrue(observedRangeHeaders.any { it?.startsWith("bytes=") == true })
        assertFalse("Expected .part file to be finalized", partFile.exists())

        val finalFile = File(dir, "${queued.id}.mp4")
        assertTrue(finalFile.exists())
        assertEquals(fullPayload.size.toLong(), finalFile.length())
        assertTrue(fullPayload.contentEquals(finalFile.readBytes()))

        // Delete removes both completed file and TiviEngine row.
        manager.deleteDownload(queued.id)
        assertFalse(finalFile.exists())
        assertTrue(engine.listDownloads().isEmpty())
    }

    @Test
    fun `cancel mid download removes partial file and deletes task`() = runTest {
        val dir = tempFolder.newFolder("vod_cancel")
        val startedLatch = CountDownLatch(1)
        val holdLatch = CountDownLatch(1)

        val stallingTransport = Interceptor { chain ->
            val req = chain.request()
            val body = object : okhttp3.ResponseBody() {
                override fun contentType() = "video/mp4".toMediaType()
                override fun contentLength() = 1024L * 1024L
                override fun source(): BufferedSource {
                    val stream = object : InputStream() {
                        private var sentHeader = false
                        override fun read(): Int {
                            val b = ByteArray(1)
                            val n = read(b, 0, 1)
                            return if (n <= 0) -1 else b[0].toInt() and 0xFF
                        }

                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            if (!sentHeader) {
                                sentHeader = true
                                val chunk = minOf(len, 4096)
                                java.util.Arrays.fill(b, off, off + chunk, 0x42.toByte())
                                startedLatch.countDown()
                                return chunk
                            }
                            holdLatch.await(5, TimeUnit.SECONDS)
                            return -1
                        }
                    }
                    return stream.source().buffer()
                }
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body)
                .build()
        }

        val engine = FakeDownloadEngineBridge(
            sources = mapOf(
                "movie-cancel" to testPlaybackSource(
                    streamId = "movie-cancel",
                    kind = StreamKind.MOVIE,
                    uri = "https://cdn.example.com/movies/cancel.mkv",
                ),
            ),
        )
        val manager = OfflineDownloadManager(
            engineBridge = engine,
            storageGuard = OfflineStorageGuard(dir, StorageSpaceReader { 10_000_000_000L }),
            downloadsDir = dir,
            baseHttpClient = OkHttpClient.Builder().addInterceptor(stallingTransport).build(),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            registerRuntime = false,
        )

        val task = manager.queueMovie("pl-1", "movie-cancel")
        assertTrue(startedLatch.await(5, TimeUnit.SECONDS))
        assertTrue(File(dir, "${task.id}.part").exists())

        holdLatch.countDown()
        manager.cancelDownload(task.id)

        assertFalse(File(dir, "${task.id}.part").exists())
        assertTrue(engine.listDownloads().isEmpty())
    }

    @Test
    fun `adaptive hls download completes with cache uri and cleans up on delete`() = runTest {
        val dir = tempFolder.newFolder("vod_hls")
        val adaptiveBackend = FakeAdaptiveDownloadBackend()
        val engine = FakeDownloadEngineBridge(
            sources = mapOf(
                "movie-hls" to testPlaybackSource(
                    streamId = "movie-hls",
                    kind = StreamKind.MOVIE,
                    uri = "https://cdn.example.com/hls/master.m3u8",
                ),
            ),
        )
        val manager = OfflineDownloadManager(
            engineBridge = engine,
            storageGuard = OfflineStorageGuard(dir, StorageSpaceReader { 10_000_000_000L }),
            downloadsDir = dir,
            adaptiveBackend = adaptiveBackend,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            registerRuntime = false,
        )

        val task = manager.queueMovie("pl-1", "movie-hls")
        assertEquals(listOf(task.id), adaptiveBackend.enqueuedIds)

        adaptiveBackend.emit(
            taskId = task.id,
            status = DownloadStatus.COMPLETED,
            bytesDownloaded = 123_456L,
            totalBytes = 123_456L,
            errorReason = null,
        )
        // Wait briefly for coroutine handler on Dispatchers.IO.
        waitUntil { engine.listDownloads().firstOrNull()?.status == DownloadStatus.COMPLETED }

        val completed = engine.listDownloads().single()
        assertEquals("cache://${task.id}", completed.localUri)

        manager.deleteDownload(task.id)
        assertTrue(task.id in adaptiveBackend.removedIds)
        assertTrue(engine.listDownloads().isEmpty())
    }

    @Test
    fun `cleartext http policy rejects insecure urls and redirects without leaking secrets`() = runTest {
        val dir = tempFolder.newFolder("vod_cleartext")
        val networkAttempted = AtomicBoolean(false)
        val engine = FakeDownloadEngineBridge(
            sources = mapOf(
                "http-blocked" to testPlaybackSource(
                    streamId = "http-blocked",
                    kind = StreamKind.MOVIE,
                    uri = "http://secret.provider.test/vod/123.mp4?token=topsecret",
                    allowCleartextHttp = false,
                ),
                "https-redirects-to-http" to testPlaybackSource(
                    streamId = "https-redirects-to-http",
                    kind = StreamKind.MOVIE,
                    uri = "https://edge.provider.test/vod/start.mp4?password=hunter2",
                    allowCleartextHttp = false,
                ),
                "http-allowed" to testPlaybackSource(
                    streamId = "http-allowed",
                    kind = StreamKind.MOVIE,
                    uri = "http://allowed.provider.test/vod/ok.mp4",
                    allowCleartextHttp = true,
                ),
            ),
        )

        val transport = Interceptor { chain ->
            networkAttempted.set(true)
            val url = chain.request().url.toString()
            if (url.startsWith("https://edge.provider.test")) {
                // Simulate redirect target arriving at DownloadPolicyInterceptor/CleartextPolicyInterceptor
                val redirectedReq = Request.Builder()
                    .url("http://insecure-hop.provider.test/vod/hop.mp4?token=leak")
                    .build()
                chain.proceed(redirectedReq)
            } else {
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(byteArrayOf(1, 2, 3, 4).toResponseBody("video/mp4".toMediaType()))
                    .build()
            }
        }

        val manager = OfflineDownloadManager(
            engineBridge = engine,
            storageGuard = OfflineStorageGuard(dir, StorageSpaceReader { 10_000_000_000L }),
            downloadsDir = dir,
            baseHttpClient = OkHttpClient.Builder().addInterceptor(transport).build(),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            registerRuntime = false,
        )

        try {
            manager.queueMovie("pl-1", "http-blocked")
            fail("Expected CleartextBlockedException")
        } catch (ex: CleartextBlockedException) {
            assertFalse(networkAttempted.get())
            assertFalse(ex.message.orEmpty().contains("secret.provider.test"))
            assertFalse(ex.message.orEmpty().contains("topsecret"))
        }

        // Redirect from HTTPS to HTTP when allowCleartextHttp=false is caught by CleartextPolicyInterceptor
        val redirectTask = manager.queueMovie("pl-1", "https-redirects-to-http")
        manager.awaitActiveDownloads()
        val failedRedirect = engine.listDownloads().single { it.id == redirectTask.id }
        assertEquals(DownloadStatus.FAILED, failedRedirect.status)
        assertFalse(failedRedirect.errorReason.orEmpty().contains("http://"))
        assertFalse(failedRedirect.errorReason.orEmpty().contains("hunter2"))

        // Explicit allowCleartextHttp=true permits HTTP download
        val allowedTask = manager.queueMovie("pl-1", "http-allowed")
        manager.awaitActiveDownloads()
        val completed = engine.listDownloads().single { it.id == allowedTask.id }
        assertEquals(DownloadStatus.COMPLETED, completed.status)
    }

    @Test
    fun `download sync executor deletes watched episodes and queues unwatched per wifi and storage rules`() =
        runTest {
            val dir = tempFolder.newFolder("vod_sync")
            val watchedLocalFile = File(dir, "task-ep1.mp4").apply {
                writeBytes(byteArrayOf(10, 20, 30, 40))
            }
            val existingCompletedTask = DownloadTaskItem(
                id = "task-ep1",
                playlistId = "pl-1",
                streamId = "ep-1",
                seriesId = "series-1",
                title = "Pilot",
                subtitle = "Show • S01E01",
                kind = DownloadMediaKind.EPISODE,
                status = DownloadStatus.COMPLETED,
                bytesDownloaded = 4L,
                totalBytes = 4L,
                localUri = "file://${watchedLocalFile.absolutePath}",
                errorReason = null,
                createdAt = 1_000L,
                updatedAt = 1_000L,
            )

            val engine = FakeDownloadEngineBridge(
                initialTasks = listOf(existingCompletedTask),
                sources = mapOf(
                    "ep-2" to testPlaybackSource("ep-2", StreamKind.EPISODE, "https://cdn.example.com/ep2.mp4"),
                    "ep-3" to testPlaybackSource("ep-3", StreamKind.EPISODE, "https://cdn.example.com/ep3.mp4"),
                ),
                syncRules = listOf(
                    DownloadSyncRule(
                        seriesId = "series-1",
                        playlistId = "pl-1",
                        seriesTitle = "Show",
                        enabled = true,
                        keepUnwatchedCount = 2u,
                        deleteWatched = true,
                        wifiOnly = true,
                        updatedAt = 1_000L,
                    ),
                ),
                syncPlan = listOf(
                    DownloadPlanAction(
                        seriesId = "series-1",
                        episodeId = "ep-1",
                        playlistId = "pl-1",
                        episodeTitle = "Pilot",
                        actionKind = "DELETE",
                        downloadTaskId = "task-ep1",
                    ),
                    DownloadPlanAction(
                        seriesId = "series-1",
                        episodeId = "ep-2",
                        playlistId = "pl-1",
                        episodeTitle = "Episode 2",
                        actionKind = "QUEUE",
                        downloadTaskId = null,
                    ),
                    DownloadPlanAction(
                        seriesId = "series-1",
                        episodeId = "ep-3",
                        playlistId = "pl-1",
                        episodeTitle = "Episode 3",
                        actionKind = "QUEUE",
                        downloadTaskId = null,
                    ),
                ),
            )

            val okTransport = Interceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(byteArrayOf(1, 2, 3, 4, 5).toResponseBody("video/mp4".toMediaType()))
                    .build()
            }

            var isWifi = false
            var freeDisk = 10_000_000_000L
            val storageGuard = OfflineStorageGuard(dir, StorageSpaceReader { freeDisk })
            val manager = OfflineDownloadManager(
                engineBridge = engine,
                storageGuard = storageGuard,
                downloadsDir = dir,
                baseHttpClient = OkHttpClient.Builder().addInterceptor(okTransport).build(),
                scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
                registerRuntime = false,
            )

            val executor = DownloadSyncExecutor(
                engineBridge = engine,
                downloadManager = manager,
                storageGuard = storageGuard,
                isUnmeteredWifi = { isWifi },
            )

            // On metered cellular: deletes watched episode, skips QUEUE because wifiOnly=true
            val meteredSummary = executor.execute()
            assertEquals(1, meteredSummary.deletedCount)
            assertEquals(0, meteredSummary.queuedCount)
            assertEquals(2, meteredSummary.skippedWifiCount)
            assertFalse(watchedLocalFile.exists())
            assertNull(engine.listDownloads().firstOrNull { it.id == "task-ep1" })

            // On Wi-Fi but low storage: skips QUEUE due to storage guard
            isWifi = true
            freeDisk = 500_000_000L
            val lowDiskSummary = executor.execute()
            assertEquals(0, lowDiskSummary.queuedCount)
            assertEquals(2, lowDiskSummary.skippedStorageCount)

            // On Wi-Fi with sufficient storage: queues ep-2 and ep-3
            freeDisk = 10_000_000_000L
            val wifiSummary = executor.execute()
            assertEquals(2, wifiSummary.queuedCount)
            manager.awaitActiveDownloads()

            val downloadedStreamIds = engine.listDownloads()
                .filter { it.status == DownloadStatus.COMPLETED }
                .map { it.streamId }
                .toSet()
            assertEquals(setOf("ep-2", "ep-3"), downloadedStreamIds)
        }

    @Test
    fun `download policy interceptor fails closed on unapproved cleartext urls`() {
        val registry = DownloadPolicyRegistry()
        registry.register(
            taskId = "task-1",
            uri = "https://cdn.example.com/master.m3u8",
            policy = DownloadNetworkPolicy(allowCleartextHttp = false, userAgent = "TiviTest/2.0"),
        )
        val interceptor = DownloadPolicyInterceptor(registry, "Default/1.0")

        val blockedReq = Request.Builder()
            .url("http://cdn.example.com/seg1.ts?token=abc")
            .header(DownloadPolicyInterceptor.HEADER_DOWNLOAD_TASK_ID, "task-1")
            .build()
        try {
            interceptor.intercept(FakeOkHttpChain(blockedReq))
            fail("Expected CleartextBlockedException")
        } catch (ex: CleartextBlockedException) {
            assertFalse(ex.message.orEmpty().contains("cdn.example.com"))
            assertFalse(ex.message.orEmpty().contains("token"))
        }

        val httpsReq = Request.Builder()
            .url("https://cdn.example.com/master.m3u8")
            .header(DownloadPolicyInterceptor.HEADER_DOWNLOAD_TASK_ID, "task-1")
            .build()
        val okResponse = interceptor.intercept(FakeOkHttpChain(httpsReq))
        assertEquals(200, okResponse.code)
        assertEquals("TiviTest/2.0", okResponse.request.header("User-Agent"))
        assertNull(okResponse.request.header(DownloadPolicyInterceptor.HEADER_DOWNLOAD_TASK_ID))
    }

    private fun waitUntil(timeoutMs: Long = 3_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            Thread.sleep(20L)
        }
        assertTrue("Timed out waiting for condition", predicate())
    }
}

private class FakeOkHttpChain(
    private val req: Request,
) : Interceptor.Chain {
    override fun request(): Request = req
    override fun proceed(request: Request): Response {
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body("ok".toResponseBody("text/plain".toMediaType()))
            .build()
    }

    override fun call(): Call = throw UnsupportedOperationException()
    override fun connectTimeoutMillis(): Int = 1000
    override fun connection(): Connection? = null
    override fun readTimeoutMillis(): Int = 1000
    override fun withConnectTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
    override fun withReadTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
    override fun withWriteTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
    override fun writeTimeoutMillis(): Int = 1000
}

private class FakeAdaptiveDownloadBackend : AdaptiveDownloadBackend {
    private var listener: AdaptiveDownloadListener? = null
    val enqueuedIds = mutableListOf<String>()
    val pausedIds = mutableListOf<String>()
    val resumedIds = mutableListOf<String>()
    val removedIds = mutableListOf<String>()

    override fun setListener(listener: AdaptiveDownloadListener?) {
        this.listener = listener
    }

    override fun enqueue(taskId: String, source: ResolvedPlaybackSource, mimeType: String?) {
        enqueuedIds += taskId
    }

    override fun pause(taskId: String) {
        pausedIds += taskId
    }

    override fun resume(taskId: String) {
        resumedIds += taskId
    }

    override fun remove(taskId: String) {
        removedIds += taskId
    }

    override fun pauseAll() {}

    fun emit(
        taskId: String,
        status: DownloadStatus,
        bytesDownloaded: Long,
        totalBytes: Long?,
        errorReason: String?,
    ) {
        listener?.onAdaptiveStateChanged(taskId, status, bytesDownloaded, totalBytes, errorReason)
    }
}

private class FakeDownloadEngineBridge(
    initialTasks: List<DownloadTaskItem> = emptyList(),
    private val sources: Map<String, ResolvedPlaybackSource> = emptyMap(),
    private val syncRules: List<DownloadSyncRule> = emptyList(),
    private val syncPlan: List<DownloadPlanAction> = emptyList(),
    private val appSettings: AppSettings = defaultSettings(),
) : DownloadEngineBridge {

    private val tasks = linkedMapOf<String, DownloadTaskItem>().apply {
        initialTasks.forEach { put(it.id, it) }
    }
    private var nextId = 1

    @Synchronized
    override fun enqueueDownload(
        playlistId: String,
        streamId: String,
        kind: DownloadMediaKind,
    ): DownloadTaskItem {
        val existing = tasks.values.firstOrNull { it.streamId == streamId && it.kind == kind }
        if (existing != null) {
            if (existing.status == DownloadStatus.COMPLETED ||
                existing.status == DownloadStatus.QUEUED ||
                existing.status == DownloadStatus.DOWNLOADING
            ) {
                return existing
            }
            val reset = existing.copy(status = DownloadStatus.QUEUED, errorReason = null)
            tasks[existing.id] = reset
            return reset
        }
        val id = "task-${nextId++}"
        val created = DownloadTaskItem(
            id = id,
            playlistId = playlistId,
            streamId = streamId,
            seriesId = null,
            title = "Title $streamId",
            subtitle = null,
            kind = kind,
            status = DownloadStatus.QUEUED,
            bytesDownloaded = 0L,
            totalBytes = null,
            localUri = null,
            errorReason = null,
            createdAt = 1_700_000_000L,
            updatedAt = 1_700_000_000L,
        )
        tasks[id] = created
        return created
    }

    @Synchronized
    override fun updateDownloadProgress(
        taskId: String,
        status: DownloadStatus,
        bytesDownloaded: Long,
        totalBytes: Long?,
        localUri: String?,
        errorReason: String?,
        nowTs: Long,
    ) {
        val current = tasks[taskId] ?: throw TiviException.NotFound()
        tasks[taskId] = current.copy(
            status = status,
            bytesDownloaded = bytesDownloaded,
            totalBytes = totalBytes ?: current.totalBytes,
            localUri = localUri ?: current.localUri,
            errorReason = errorReason,
            updatedAt = nowTs,
        )
    }

    @Synchronized
    override fun deleteDownload(taskId: String): String? {
        val removed = tasks.remove(taskId) ?: throw TiviException.NotFound()
        return removed.localUri
    }

    @Synchronized
    override fun listDownloads(): List<DownloadTaskItem> = tasks.values.toList()

    override fun resolvePlaybackSource(
        streamId: String,
        kind: StreamKind,
        includeHidden: Boolean,
    ): ResolvedPlaybackSource = sources[streamId] ?: throw TiviException.NotFound()

    override fun getAppSettings(): AppSettings = appSettings

    override fun computeDownloadSyncPlan(): List<DownloadPlanAction> = syncPlan

    override fun listDownloadSyncRules(): List<DownloadSyncRule> = syncRules
}

private fun defaultSettings(
    storageReserveBytes: Long = OfflineStorageGuard.DEFAULT_RESERVE_BYTES,
): AppSettings = AppSettings(
    amoledBlack = false,
    storageReserveBytes = storageReserveBytes,
    dvrMaxDurationSecs = 14_400L,
    bufferMinMs = 15_000,
    bufferMaxMs = 50_000,
    biometricLockEnabled = false,
    eqPreset = "Flat",
)

private fun testPlaybackSource(
    streamId: String,
    kind: StreamKind,
    uri: String,
    allowCleartextHttp: Boolean = false,
): ResolvedPlaybackSource = ResolvedPlaybackSource(
    streamId = streamId,
    playlistId = "pl-1",
    kind = kind,
    title = "Title $streamId",
    uri = uri,
    isLocalOffline = false,
    offlineCacheKey = null,
    userAgent = "SadaTV-Test/1.0",
    headersJson = null,
    allowCleartextHttp = allowCleartextHttp,
    resumePositionMs = 0L,
    durationMs = 120_000L,
)
