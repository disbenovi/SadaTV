package app.navi.sadatv.feature.player

import androidx.media3.common.Player
import androidx.media3.ui.PlayerView
import app.navi.sadatv.core.player.AspectMode
import app.navi.sadatv.core.player.MultiViewController
import app.navi.sadatv.core.player.OfflineMediaSourceProvider
import app.navi.sadatv.core.player.PlaybackEngineBridge
import app.navi.sadatv.core.player.PlaybackLoadState
import app.navi.sadatv.core.player.PlayerBackend
import app.navi.sadatv.core.player.PlayerBackendFactory
import app.navi.sadatv.core.player.PlayerBackendListener
import app.navi.sadatv.core.player.PlayerController
import app.navi.sadatv.core.player.PlayerErrorCode
import app.navi.sadatv.core.player.TracksSnapshot
import app.navi.sadatv.feature.onboarding.MainDispatcherRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import uniffi.tivi_core.AppSettings
import uniffi.tivi_core.ResolvedPlaybackSource
import uniffi.tivi_core.StreamKind
import uniffi.tivi_core.VirtualChannelEntry
import uniffi.tivi_core.VirtualNowPlaying

@OptIn(ExperimentalCoroutinesApi::class)
class PlayerGestureControlTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun controlsAutoHideOnlyWhenActivelyPlayingWithoutOpenSheetOrPip() {
        assertTrue(
            PlayerGestureLogic.shouldAutoHideControls(
                loadState = PlaybackLoadState.Ready(isPlaying = true),
                hasOpenSheet = false,
                isInPip = false,
            ),
        )
        assertFalse(
            PlayerGestureLogic.shouldAutoHideControls(
                loadState = PlaybackLoadState.Ready(isPlaying = false),
                hasOpenSheet = false,
                isInPip = false,
            ),
        )
        assertFalse(
            PlayerGestureLogic.shouldAutoHideControls(
                loadState = PlaybackLoadState.Buffering,
                hasOpenSheet = false,
                isInPip = false,
            ),
        )
        assertFalse(
            PlayerGestureLogic.shouldAutoHideControls(
                loadState = PlaybackLoadState.Failed(PlayerErrorCode.NETWORK_ERROR, canRetry = true),
                hasOpenSheet = false,
                isInPip = false,
            ),
        )
        assertFalse(
            PlayerGestureLogic.shouldAutoHideControls(
                loadState = PlaybackLoadState.Ready(isPlaying = true),
                hasOpenSheet = true,
                isInPip = false,
            ),
        )
        assertFalse(
            PlayerGestureLogic.shouldAutoHideControls(
                loadState = PlaybackLoadState.Ready(isPlaying = true),
                hasOpenSheet = false,
                isInPip = true,
            ),
        )
    }

    @Test
    fun zapIndexBoundsAndAspectCycleBehaveDeterministically() {
        assertEquals(-1, PlayerGestureLogic.clampZapTargetIndex(0, 0))
        assertEquals(0, PlayerGestureLogic.clampZapTargetIndex(-3, 5))
        assertEquals(4, PlayerGestureLogic.clampZapTargetIndex(99, 5))
        assertEquals(2, PlayerGestureLogic.clampZapTargetIndex(2, 5))

        var mode = AspectMode.FIT
        val visited = mutableListOf(mode)
        repeat(AspectMode.entries.size) {
            mode = PlayerGestureLogic.nextAspectMode(mode)
            visited += mode
        }
        assertEquals(AspectMode.FIT, visited.last())
        assertEquals(AspectMode.entries.size, visited.dropLast(1).distinct().size)
    }

    @Test
    fun verticalSwipeClampsBrightnessAndVolumeAndZones() {
        assertEquals(DoubleTapZone.LEFT, PlayerGestureLogic.classifyHorizontalZone(100f, 1000f))
        assertEquals(DoubleTapZone.CENTER, PlayerGestureLogic.classifyHorizontalZone(500f, 1000f))
        assertEquals(DoubleTapZone.RIGHT, PlayerGestureLogic.classifyHorizontalZone(900f, 1000f))

        // Dragging up (negative deltaY) increases brightness/volume up to ceiling 1.0f
        assertEquals(
            1.0f,
            PlayerGestureLogic.computeBrightnessAfterVerticalDrag(0.8f, -500f, 1000f),
            0.001f,
        )
        // Dragging down (positive deltaY) clamps brightness to 0.01f floor
        assertEquals(
            0.01f,
            PlayerGestureLogic.computeBrightnessAfterVerticalDrag(0.2f, 800f, 1000f),
            0.001f,
        )
        assertEquals(
            15,
            PlayerGestureLogic.volumeIndexFromFraction(1.5f, 15),
        )
        assertEquals(
            0,
            PlayerGestureLogic.volumeIndexFromFraction(-0.4f, 15),
        )
    }

    @Test
    fun multiViewSlotPromotionClearsMultiViewAndStartsFullscreenPlayback() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val bridge = object : PlaybackEngineBridge {
            override fun resolvePlaybackSource(
                streamId: String,
                kind: StreamKind,
                includeHidden: Boolean,
            ): ResolvedPlaybackSource = ResolvedPlaybackSource(
                streamId = streamId,
                playlistId = "pl-1",
                kind = kind,
                title = "Channel $streamId",
                uri = "https://stream.example.invalid/live.m3u8",
                isLocalOffline = false,
                offlineCacheKey = null,
                userAgent = null,
                headersJson = null,
                allowCleartextHttp = false,
                resumePositionMs = 0L,
                durationMs = null,
            )

            override fun resolveCatchupSource(
                channelId: String,
                startTs: Long,
                endTs: Long,
                includeHidden: Boolean,
            ): ResolvedPlaybackSource = resolvePlaybackSource(channelId, StreamKind.CATCHUP, includeHidden)

            override fun resolveVirtualChannelNow(virtualChannelId: String, nowTs: Long): VirtualNowPlaying =
                VirtualNowPlaying(
                    virtualChannelId = virtualChannelId,
                    entry = VirtualChannelEntry("e", virtualChannelId, "s", StreamKind.LIVE, "T", 60L, 1),
                    seekOffsetMs = 0L,
                    endsAtTs = nowTs + 60L,
                    nextEntry = null,
                )

            override fun recordWatchProgress(
                playlistId: String,
                streamId: String,
                kind: StreamKind,
                positionMs: Long,
                durationMs: Long,
                nowTs: Long,
            ) = Unit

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

        val createdBackends = mutableListOf<FakeGesturePlayerBackend>()
        val factory = PlayerBackendFactory { _, _ ->
            FakeGesturePlayerBackend().also { createdBackends += it }
        }
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val multiView = MultiViewController(
            engineBridge = bridge,
            backendFactory = factory,
            scope = scope,
            ioDispatcher = dispatcher,
        )
        val player = PlayerController(
            engineBridge = bridge,
            backendFactory = factory,
            scope = scope,
            ioDispatcher = dispatcher,
        )

        val slot1 = multiView.addSlot(streamId = "s-1", title = "One")!!
        val slot2 = multiView.addSlot(streamId = "s-2", title = "Two")!!
        assertEquals(2, multiView.state.value.slots.size)

        val promoted = multiView.promoteToFullscreen(slot2.slotId, player)
        assertTrue(promoted)
        assertTrue(multiView.state.value.slots.isEmpty())
        assertTrue(createdBackends[0].released)
        assertTrue(createdBackends[1].released)
        assertTrue(player.uiState.value.isFullscreen)
        assertEquals("s-2", player.uiState.value.active?.streamId)
        assertFalse(slot1.slotId == slot2.slotId)

        player.release()
        multiView.release()
    }
}

private class FakeGesturePlayerBackend : PlayerBackend {
    override var currentPositionMs: Long = 0L
    override var durationMs: Long = 0L
    override var bufferedPositionMs: Long = 0L
    override var isPlaying: Boolean = true
    override var playbackState: Int = Player.STATE_READY
    override var audioSessionId: Int = 12
    override var volume: Float = 1f
    var released: Boolean = false
    private val listeners = mutableListOf<PlayerBackendListener>()

    override fun prepareSource(
        source: ResolvedPlaybackSource,
        metadata: androidx.media3.common.MediaMetadata,
        startPositionMs: Long,
        offlineMediaSourceProvider: OfflineMediaSourceProvider?,
    ) {
        listeners.forEach { it.onPlaybackStateChanged(Player.STATE_READY, true) }
    }

    override fun play() { isPlaying = true }
    override fun pause() { isPlaying = false }
    override fun stop() { isPlaying = false }
    override fun seekTo(positionMs: Long) { currentPositionMs = positionMs }
    override fun setPlaybackSpeed(speed: Float) = Unit
    override fun getTracks(): TracksSnapshot = TracksSnapshot()
    override fun selectAudioTrack(groupIndex: Int, trackIndex: Int) = Unit
    override fun selectSubtitleTrack(groupIndex: Int, trackIndex: Int) = Unit
    override fun disableSubtitles() = Unit
    override fun attachToPlayerView(playerView: PlayerView, aspectMode: AspectMode) = Unit
    override fun detachFromPlayerView(playerView: PlayerView) = Unit
    override fun applyAspectMode(playerView: PlayerView, aspectMode: AspectMode) = Unit
    override fun asMedia3Player(): Player? = null
    override fun addListener(listener: PlayerBackendListener) { listeners += listener }
    override fun removeListener(listener: PlayerBackendListener) { listeners -= listener }
    override fun release() { released = true }
}
