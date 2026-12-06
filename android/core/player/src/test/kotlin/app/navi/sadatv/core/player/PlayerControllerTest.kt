package app.navi.sadatv.core.player

import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.Connection
import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import uniffi.tivi_core.AppSettings
import uniffi.tivi_core.CatchupMode
import uniffi.tivi_core.LiveChannel
import uniffi.tivi_core.ResolvedPlaybackSource
import uniffi.tivi_core.StreamKind
import uniffi.tivi_core.TiviException
import uniffi.tivi_core.VirtualChannelEntry
import uniffi.tivi_core.VirtualNowPlaying
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class PlayerControllerTest {

    @Test
    fun `vod playback resumes from saved position and auto saves every 5s and marks watched at 95 percent`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val engine = FakePlaybackEngineBridge(
                sources = mapOf(
                    "movie-1" to testSource(
                        streamId = "movie-1",
                        kind = StreamKind.MOVIE,
                        uri = "https://cdn.example.com/movie1.mp4",
                        resumePositionMs = 45_000L,
                        durationMs = 100_000L,
                    ),
                ),
            )
            val backendFactory = RecordingPlayerBackendFactory()
            val controller = createController(engine, backendFactory, dispatcher, this)

            controller.playStream("movie-1", StreamKind.MOVIE, subtitle = "Action")
            runCurrent()

            val backend = backendFactory.backends.single()
            assertEquals(45_000L, backend.preparedStartPositionMs)
            assertEquals(PlaybackRouteKind.NETWORK, backend.preparedRouteKind)

            backend.simulateReady(isPlaying = true)
            backend.positionMs = 52_000L
            advanceTimeBy(5_000L)
            runCurrent()

            assertTrue(engine.recordedProgress.isNotEmpty())
            val firstSave = engine.recordedProgress.last()
            assertEquals("movie-1", firstSave.streamId)
            assertEquals(StreamKind.MOVIE, firstSave.kind)
            assertEquals(52_000L, firstSave.positionMs)
            assertEquals(100_000L, firstSave.durationMs)

            // Reaching end flushes >= 95% (full duration) so Rust marks watched.
            backend.positionMs = 98_000L
            backend.simulateEnded()
            runCurrent()

            val endSave = engine.recordedProgress.last()
            assertEquals(100_000L, endSave.positionMs)
            assertEquals(100_000L, endSave.durationMs)
            assertTrue(endSave.positionMs * 100 >= endSave.durationMs * 95)

            controller.release()
        }

    @Test
    fun `vod already at or above 95 percent restarts from beginning`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engine = FakePlaybackEngineBridge(
            sources = mapOf(
                "ep-95" to testSource(
                    streamId = "ep-95",
                    kind = StreamKind.EPISODE,
                    uri = "https://cdn.example.com/ep95.mp4",
                    resumePositionMs = 95_000L,
                    durationMs = 100_000L,
                ),
            ),
        )
        val backendFactory = RecordingPlayerBackendFactory()
        val controller = createController(engine, backendFactory, dispatcher, this)

        controller.playStream("ep-95", StreamKind.EPISODE)
        runCurrent()

        assertEquals(0L, backendFactory.backends.single().preparedStartPositionMs)
        controller.release()
    }

    @Test
    fun `live channel zapping preserves single backend and records recent channel history`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val channels = listOf(
            testLiveChannel("ch-1", "News 1"),
            testLiveChannel("ch-2", "Sports 2"),
            testLiveChannel("ch-3", "Cinema 3"),
        )
        val engine = FakePlaybackEngineBridge(
            sources = channels.associate { ch ->
                ch.id to testSource(
                    streamId = ch.id,
                    kind = StreamKind.LIVE,
                    uri = "https://cdn.example.com/${ch.id}.m3u8",
                ).copy(title = ch.name)
            },
        )
        val backendFactory = RecordingPlayerBackendFactory()
        val controller = createController(engine, backendFactory, dispatcher, this)

        controller.playChannelList(channels, startIndex = 0)
        advanceUntilIdle()
        assertEquals(0, controller.uiState.value.currentChannelIndex)
        assertTrue(controller.uiState.value.canZapNext)
        assertTrue(controller.uiState.value.canZapPrevious)

        // Fullscreen & PiP transitions do not recreate backend
        controller.setFullscreen(true)
        controller.setPictureInPicture(true)
        controller.setPictureInPicture(false)
        assertEquals(1, backendFactory.backends.size)

        assertTrue(controller.zapNext())
        advanceUntilIdle()
        assertEquals(1, controller.uiState.value.currentChannelIndex)
        assertEquals("ch-2", controller.uiState.value.active?.streamId)

        assertTrue(controller.zapPrevious())
        advanceUntilIdle()
        assertEquals(0, controller.uiState.value.currentChannelIndex)

        // Wrap around backwards to last channel
        assertTrue(controller.zapPrevious())
        advanceUntilIdle()
        assertEquals(2, controller.uiState.value.currentChannelIndex)
        assertEquals("ch-3", controller.uiState.value.active?.streamId)

        // Backend was never recreated across all zaps and mode transitions
        assertEquals(1, backendFactory.backends.size)
        assertEquals(
            listOf("ch-1", "ch-2", "ch-1", "ch-3"),
            engine.recordedProgress.filter { it.kind == StreamKind.LIVE }.map { it.streamId },
        )

        controller.release()
    }

    @Test
    fun `catchup and virtual 24_7 channel playback resolve expected offsets without corrupting vod history`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val engine = FakePlaybackEngineBridge(
                sources = mapOf(
                    "movie-vc" to testSource(
                        streamId = "movie-vc",
                        kind = StreamKind.MOVIE,
                        uri = "https://cdn.example.com/vc_movie.mp4",
                        resumePositionMs = 12_000L,
                        durationMs = 3_600_000L,
                    ),
                ),
                catchupSources = mapOf(
                    "ch-catchup" to testSource(
                        streamId = "ch-catchup",
                        kind = StreamKind.CATCHUP,
                        uri = "https://cdn.example.com/catchup.m3u8?start=1000",
                        durationMs = 1_800_000L,
                    ),
                ),
                virtualNowPlaying = mapOf(
                    "vc-1" to VirtualNowPlaying(
                        virtualChannelId = "vc-1",
                        entry = VirtualChannelEntry(
                            id = "e-1",
                            virtualChannelId = "vc-1",
                            streamId = "movie-vc",
                            kind = StreamKind.MOVIE,
                            title = "Retro Marathon",
                            durationSecs = 3_600L,
                            sortOrder = 0,
                        ),
                        seekOffsetMs = 185_000L,
                        endsAtTs = 2_000_000L,
                        nextEntry = VirtualChannelEntry(
                            id = "e-2",
                            virtualChannelId = "vc-1",
                            streamId = "movie-vc-2",
                            kind = StreamKind.MOVIE,
                            title = "Next Feature",
                            durationSecs = 1_800L,
                            sortOrder = 1,
                        ),
                    ),
                ),
            )
            val backendFactory = RecordingPlayerBackendFactory()
            val controller = createController(engine, backendFactory, dispatcher, this)

            controller.playCatchup("ch-catchup", startTs = 1_000L, endTs = 2_800L, title = "Morning Show")
            advanceUntilIdle()
            assertEquals(true, controller.uiState.value.active?.isCatchup)
            assertEquals("Morning Show", controller.uiState.value.active?.title)
            assertEquals(0L, backendFactory.backends.single().preparedStartPositionMs)

            controller.playVirtualChannel("vc-1", channelTitle = "24/7 Retro")
            advanceUntilIdle()
            val active = controller.uiState.value.active
            assertNotNull(active)
            assertEquals("vc-1", active?.virtualChannelId)
            assertEquals(true, active?.isLive)
            assertEquals(185_000L, backendFactory.backends.single().preparedStartPositionMs)

            // Virtual channel playback should not pollute VOD resume watch history.
            backendFactory.backends.single().simulateReady(isPlaying = true)
            advanceTimeBy(10_000L)
            advanceUntilIdle()
            assertTrue(engine.recordedProgress.isEmpty())

            controller.release()
        }

    @Test
    fun `cleartext http policy rejects http when disabled and allows when enabled`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engine = FakePlaybackEngineBridge(
            sources = mapOf(
                "http-blocked" to testSource(
                    streamId = "http-blocked",
                    kind = StreamKind.LIVE,
                    uri = "http://insecure.example.com/live.m3u8?token=secret123",
                    allowCleartextHttp = false,
                ),
                "http-allowed" to testSource(
                    streamId = "http-allowed",
                    kind = StreamKind.LIVE,
                    uri = "http://allowed.example.com/live.m3u8",
                    allowCleartextHttp = true,
                ),
            ),
        )
        val backendFactory = RecordingPlayerBackendFactory()
        val controller = createController(engine, backendFactory, dispatcher, this)

        controller.playStream("http-blocked", StreamKind.LIVE)
        advanceUntilIdle()

        val currentLoadState = controller.uiState.value.loadState
        assertTrue("Expected Failed, got $currentLoadState", currentLoadState is PlaybackLoadState.Failed)
        val failed = currentLoadState as PlaybackLoadState.Failed
        assertEquals(PlayerErrorCode.CLEARTEXT_BLOCKED, failed?.code)
        assertFalse(failed?.canRetry ?: true)
        assertTrue(backendFactory.backends.isEmpty())

        controller.playStream("http-allowed", StreamKind.LIVE)
        advanceUntilIdle()
        assertEquals(1, backendFactory.backends.size)
        assertEquals(PlaybackRouteKind.NETWORK, backendFactory.backends.single().preparedRouteKind)

        controller.release()
    }

    @Test
    fun `okhttp cleartext interceptor enforces policy on requests and redirects without leaking url`() {
        var allowCleartext = false
        val interceptor = CleartextPolicyInterceptor { allowCleartext }

        val httpRequest = Request.Builder().url("http://secret.example.com/stream?password=123").build()
        try {
            interceptor.intercept(FakeInterceptorChain(httpRequest))
            fail("Expected CleartextBlockedException")
        } catch (ex: CleartextBlockedException) {
            assertFalse(ex.message.orEmpty().contains("secret.example.com"))
            assertFalse(ex.message.orEmpty().contains("password"))
        }

        val httpsRequest = Request.Builder().url("https://secure.example.com/stream").build()
        val httpsResponse = interceptor.intercept(FakeInterceptorChain(httpsRequest))
        assertEquals(200, httpsResponse.code)

        allowCleartext = true
        val permittedHttpResponse = interceptor.intercept(FakeInterceptorChain(httpRequest))
        assertEquals(200, permittedHttpResponse.code)
    }

    @Test
    fun `offline cache key and file uris route locally without network or cleartext failure`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val offlineProvider = FakeOfflineMediaSourceProvider(availableKeys = setOf("cache-key-1"))
        val engine = FakePlaybackEngineBridge(
            sources = mapOf(
                "offline-hls" to testSource(
                    streamId = "offline-hls",
                    kind = StreamKind.MOVIE,
                    uri = "http://origin.example.com/master.m3u8",
                    allowCleartextHttp = false,
                    isLocalOffline = true,
                    offlineCacheKey = "cache-key-1",
                ),
                "missing-cache" to testSource(
                    streamId = "missing-cache",
                    kind = StreamKind.MOVIE,
                    uri = "https://origin.example.com/master.m3u8",
                    isLocalOffline = true,
                    offlineCacheKey = "cache-missing",
                ),
                "dvr-file" to testSource(
                    streamId = "dvr-file",
                    kind = StreamKind.DVR,
                    uri = "file:///data/user/0/app/files/dvr/rec1.ts",
                    isLocalOffline = true,
                    offlineCacheKey = null,
                ),
            ),
        )
        val backendFactory = RecordingPlayerBackendFactory()
        val controller = createController(
            engine = engine,
            backendFactory = backendFactory,
            dispatcher = dispatcher,
            scope = this,
            offlineProvider = offlineProvider,
        )

        controller.playStream("offline-hls", StreamKind.MOVIE)
        runCurrent()
        val backend = backendFactory.backends.single()
        assertEquals(PlaybackRouteKind.OFFLINE_CACHE, backend.preparedRouteKind)
        assertEquals(listOf("cache-key-1"), offlineProvider.requestedKeys)
        assertEquals(true, controller.uiState.value.active?.isLocalOffline)

        controller.playStream("missing-cache", StreamKind.MOVIE)
        runCurrent()
        val missingFailed = controller.uiState.value.loadState as? PlaybackLoadState.Failed
        assertEquals(PlayerErrorCode.OFFLINE_CACHE_MISSING, missingFailed?.code)

        controller.playStream("dvr-file", StreamKind.DVR)
        runCurrent()
        assertEquals(PlaybackRouteKind.LOCAL_FILE, backend.preparedRouteKind)

        controller.release()
    }

    @Test
    fun `metadata sanitizer and error mapping never leak credentials or raw urls`() {
        assertNull(PlaybackSanitizer.sanitizeArtworkUrl("https://user:pass@cdn.example.com/logo.png"))
        assertNull(PlaybackSanitizer.sanitizeArtworkUrl("https://cdn.example.com/logo.png?token=abc"))
        assertEquals(
            "https://cdn.example.com/logo.png",
            PlaybackSanitizer.sanitizeArtworkUrl("https://cdn.example.com/logo.png"),
        )

        assertEquals(
            PlayerErrorCode.HIDDEN_OR_LOCKED,
            PlaybackSanitizer.mapThrowableToErrorCode(TiviException.Unauthorized()),
        )
        assertEquals(
            PlayerErrorCode.HTTP_UNAUTHORIZED,
            PlaybackSanitizer.mapThrowableToErrorCode(TiviException.HttpStatus(403u)),
        )
        assertEquals(
            PlayerErrorCode.HTTP_NOT_FOUND,
            PlaybackSanitizer.mapThrowableToErrorCode(TiviException.HttpStatus(404u)),
        )
        assertEquals(
            PlayerErrorCode.HTTP_SERVER_ERROR,
            PlaybackSanitizer.mapThrowableToErrorCode(TiviException.HttpStatus(502u)),
        )
        assertEquals(
            PlayerErrorCode.CLEARTEXT_BLOCKED,
            PlaybackSanitizer.mapThrowableToErrorCode(TiviException.CleartextBlocked()),
        )
        assertEquals(
            PlayerErrorCode.DECODER_ERROR,
            PlaybackSanitizer.mapThrowableToErrorCode(
                PlaybackException(
                    "decoder failed",
                    null,
                    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                ),
            ),
        )
        assertEquals(
            mapOf("Referer" to "https://player.example.com", "X-Custom" to "val"),
            PlaybackSanitizer.parseHeadersJson(
                """{"User-Agent":"IgnoreMe","Referer":"https://player.example.com","X-Custom":"val"}""",
            ),
        )
    }

    @Test
    fun `speed clamping aspect mode and track selection update state and backend`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engine = FakePlaybackEngineBridge(
            sources = mapOf(
                "vod-1" to testSource("vod-1", StreamKind.MOVIE, "https://cdn.example.com/vod1.mkv"),
            ),
        )
        val backendFactory = RecordingPlayerBackendFactory()
        val controller = createController(engine, backendFactory, dispatcher, this)

        controller.playStream("vod-1", StreamKind.MOVIE)
        runCurrent()
        val backend = backendFactory.backends.single()

        controller.setPlaybackSpeed(5.0f)
        assertEquals(2.0f, controller.uiState.value.playbackSpeed, 0.001f)
        assertEquals(2.0f, backend.speed, 0.001f)

        controller.setPlaybackSpeed(0.1f)
        assertEquals(0.25f, controller.uiState.value.playbackSpeed, 0.001f)
        assertEquals(0.25f, backend.speed, 0.001f)

        controller.setAspectMode(AspectMode.RATIO_16_9)
        assertEquals(AspectMode.RATIO_16_9, controller.uiState.value.aspectMode)

        controller.selectAudioTrack(1, 0)
        assertEquals(1 to 0, backend.selectedAudio)

        controller.selectSubtitleTrack(2, 1)
        assertEquals(2 to 1, backend.selectedSubtitle)

        controller.disableSubtitles()
        assertTrue(backend.subtitlesDisabled)

        controller.release()
    }

    private fun createController(
        engine: FakePlaybackEngineBridge,
        backendFactory: RecordingPlayerBackendFactory,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        scope: TestScope,
        offlineProvider: OfflineMediaSourceProvider? = null,
    ): PlayerController {
        var nowMs = 1_700_000_000_000L
        return PlayerController(
            engineBridge = engine,
            backendFactory = backendFactory,
            offlineMediaSourceProvider = offlineProvider,
            scope = kotlinx.coroutines.CoroutineScope(dispatcher),
            ioDispatcher = dispatcher,
            clockNowMs = { nowMs },
            progressSaveIntervalMs = 5_000L,
            equalizerController = EqualizerController(effectsFactory = { null }),
        )
    }

    private class FakeInterceptorChain(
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
}

internal class FakeOfflineMediaSourceProvider(
    private val availableKeys: Set<String> = emptySet(),
) : OfflineMediaSourceProvider {
    val requestedKeys = mutableListOf<String>()

    override fun createOfflineMediaSource(cacheKey: String, uri: String): MediaSource? {
        requestedKeys += cacheKey
        if (cacheKey !in availableKeys) return null
        return Proxy.newProxyInstance(
            MediaSource::class.java.classLoader,
            arrayOf(MediaSource::class.java),
        ) { _, _, _ -> null } as MediaSource
    }
}

internal data class RecordedProgress(
    val playlistId: String,
    val streamId: String,
    val kind: StreamKind,
    val positionMs: Long,
    val durationMs: Long,
    val nowTs: Long,
)

internal class FakePlaybackEngineBridge(
    private val sources: Map<String, ResolvedPlaybackSource> = emptyMap(),
    private val catchupSources: Map<String, ResolvedPlaybackSource> = emptyMap(),
    private val virtualNowPlaying: Map<String, VirtualNowPlaying> = emptyMap(),
) : PlaybackEngineBridge {
    val recordedProgress = mutableListOf<RecordedProgress>()

    override fun resolvePlaybackSource(
        streamId: String,
        kind: StreamKind,
        includeHidden: Boolean,
    ): ResolvedPlaybackSource = sources[streamId] ?: throw TiviException.NotFound()

    override fun resolveCatchupSource(
        channelId: String,
        startTs: Long,
        endTs: Long,
        includeHidden: Boolean,
    ): ResolvedPlaybackSource = catchupSources[channelId] ?: throw TiviException.NotFound()

    override fun resolveVirtualChannelNow(
        virtualChannelId: String,
        nowTs: Long,
    ): VirtualNowPlaying = virtualNowPlaying[virtualChannelId] ?: throw TiviException.NotFound()

    override fun recordWatchProgress(
        playlistId: String,
        streamId: String,
        kind: StreamKind,
        positionMs: Long,
        durationMs: Long,
        nowTs: Long,
    ) {
        recordedProgress += RecordedProgress(playlistId, streamId, kind, positionMs, durationMs, nowTs)
    }

    override fun getAppSettings(): AppSettings = AppSettings(
        amoledBlack = false,
        storageReserveBytes = 2_147_483_648L,
        dvrMaxDurationSecs = 14_400L,
        bufferMinMs = 15_000,
        bufferMaxMs = 50_000,
        biometricLockEnabled = false,
        eqPreset = "Flat",
    )
}

internal class RecordingPlayerBackendFactory : PlayerBackendFactory {
    val backends = mutableListOf<FakePlayerBackend>()
    override fun create(bufferMinMs: Int, bufferMaxMs: Int): PlayerBackend {
        return FakePlayerBackend().also { backends += it }
    }
}

internal class FakePlayerBackend : PlayerBackend {
    var positionMs: Long = 0L
    var totalDurationMs: Long = 0L
    var bufferedMs: Long = 0L
    var playing: Boolean = false
    var state: Int = Player.STATE_IDLE
    var sessionId: Int = 42
    var speed: Float = 1.0f
    var released: Boolean = false
    var preparedSource: ResolvedPlaybackSource? = null
    var preparedRouteKind: PlaybackRouteKind? = null
    var preparedStartPositionMs: Long = -1L
    var selectedAudio: Pair<Int, Int>? = null
    var selectedSubtitle: Pair<Int, Int>? = null
    var subtitlesDisabled: Boolean = false
    val volumeHistory = mutableListOf<Float>()

    private val listeners = linkedSetOf<PlayerBackendListener>()

    override val currentPositionMs: Long get() = positionMs
    override val durationMs: Long get() = totalDurationMs
    override val bufferedPositionMs: Long get() = bufferedMs
    override val isPlaying: Boolean get() = playing
    override val playbackState: Int get() = state
    override val audioSessionId: Int get() = sessionId
    override var volume: Float = 1.0f
        set(value) {
            field = value
            volumeHistory += value
        }

    override fun prepareSource(
        source: ResolvedPlaybackSource,
        metadata: MediaMetadata,
        startPositionMs: Long,
        offlineMediaSourceProvider: OfflineMediaSourceProvider?,
    ) {
        preparedSource = source
        preparedRouteKind = PlaybackSanitizer.resolveRouteKind(source)
        preparedStartPositionMs = startPositionMs
        totalDurationMs = source.durationMs ?: 0L
        positionMs = startPositionMs
        if (preparedRouteKind == PlaybackRouteKind.OFFLINE_CACHE) {
            val ms = offlineMediaSourceProvider?.createOfflineMediaSource(
                source.offlineCacheKey.orEmpty(),
                source.uri,
            )
            if (ms == null) {
                listeners.toList().forEach { it.onPlaybackError(PlayerErrorCode.OFFLINE_CACHE_MISSING) }
                return
            }
        }
        state = Player.STATE_BUFFERING
        listeners.toList().forEach { it.onPlaybackStateChanged(state, false) }
    }

    fun simulateReady(isPlaying: Boolean) {
        state = Player.STATE_READY
        playing = isPlaying
        listeners.toList().forEach { it.onPlaybackStateChanged(state, isPlaying) }
    }

    fun simulateEnded() {
        state = Player.STATE_ENDED
        playing = false
        listeners.toList().forEach { it.onPlaybackStateChanged(state, false) }
    }

    override fun play() {
        playing = true
        state = Player.STATE_READY
        listeners.toList().forEach { it.onPlaybackStateChanged(state, true) }
    }

    override fun pause() {
        playing = false
        listeners.toList().forEach { it.onPlaybackStateChanged(state, false) }
    }

    override fun stop() {
        playing = false
        state = Player.STATE_IDLE
    }

    override fun seekTo(positionMs: Long) {
        this.positionMs = positionMs
    }

    override fun setPlaybackSpeed(speed: Float) {
        this.speed = speed
    }

    override fun getTracks(): TracksSnapshot = TracksSnapshot()

    override fun selectAudioTrack(groupIndex: Int, trackIndex: Int) {
        selectedAudio = groupIndex to trackIndex
    }

    override fun selectSubtitleTrack(groupIndex: Int, trackIndex: Int) {
        subtitlesDisabled = false
        selectedSubtitle = groupIndex to trackIndex
    }

    override fun disableSubtitles() {
        subtitlesDisabled = true
    }

    override fun attachToPlayerView(playerView: PlayerView, aspectMode: AspectMode) {}
    override fun detachFromPlayerView(playerView: PlayerView) {}
    override fun applyAspectMode(playerView: PlayerView, aspectMode: AspectMode) {}
    override fun asMedia3Player(): Player? = null
    override fun addListener(listener: PlayerBackendListener) {
        listeners.add(listener)
    }

    override fun removeListener(listener: PlayerBackendListener) {
        listeners.remove(listener)
    }

    override fun release() {
        released = true
        listeners.clear()
    }
}

internal fun testSource(
    streamId: String,
    kind: StreamKind,
    uri: String,
    allowCleartextHttp: Boolean = false,
    isLocalOffline: Boolean = false,
    offlineCacheKey: String? = null,
    resumePositionMs: Long = 0L,
    durationMs: Long? = null,
): ResolvedPlaybackSource = ResolvedPlaybackSource(
    streamId = streamId,
    playlistId = "pl-1",
    kind = kind,
    title = "Title $streamId",
    uri = uri,
    isLocalOffline = isLocalOffline,
    offlineCacheKey = offlineCacheKey,
    userAgent = "SadaTV-Test/1.0",
    headersJson = null,
    allowCleartextHttp = allowCleartextHttp,
    resumePositionMs = resumePositionMs,
    durationMs = durationMs,
)

internal fun testLiveChannel(id: String, name: String): LiveChannel = LiveChannel(
    id = id,
    playlistId = "pl-1",
    providerStreamId = id,
    categoryId = "cat-1",
    categoryName = "General",
    name = name,
    streamNumber = 1,
    logoUrl = "https://cdn.example.com/$id.png",
    epgChannelId = id,
    catchupMode = CatchupMode.NONE,
    catchupDays = 0,
    isFavorite = false,
    isHidden = false,
    sortOrder = 0,
)
