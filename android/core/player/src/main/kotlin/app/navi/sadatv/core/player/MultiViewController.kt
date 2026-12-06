package app.navi.sadatv.core.player

import android.content.Context
import androidx.media3.common.Player
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.tivi_core.LiveChannel
import uniffi.tivi_core.StreamKind
import uniffi.tivi_core.TiviEngineInterface
import java.util.UUID

/**
 * Multi-View playback orchestrator supporting 2–4 simultaneous streams with
 * strict `<= 4` slot capping, atomic single-audio-focus (`<= 1` unmuted slot),
 * swap/remove with immediate decoder release, and fullscreen promotion.
 */
class MultiViewController(
    private val engineBridge: PlaybackEngineBridge,
    private val backendFactory: PlayerBackendFactory,
    @Volatile private var offlineMediaSourceProvider: OfflineMediaSourceProvider? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    constructor(
        context: Context,
        engine: TiviEngineInterface,
        offlineMediaSourceProvider: OfflineMediaSourceProvider? = null,
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(
        engineBridge = TiviEnginePlaybackBridge(engine),
        backendFactory = PlayerBackendFactory { minMs, maxMs ->
            ExoPlayerBackend(context, minMs, maxMs)
        },
        offlineMediaSourceProvider = offlineMediaSourceProvider,
        scope = scope,
        ioDispatcher = ioDispatcher,
    )

    private data class SlotEntry(
        val slotId: String,
        val streamId: String,
        val playlistId: String,
        val kind: StreamKind,
        val title: String,
        val subtitle: String?,
        val artworkUrl: String?,
        val loadState: PlaybackLoadState,
        val isMuted: Boolean,
        val isPrimaryAudio: Boolean,
        val aspectMode: AspectMode,
        val backend: PlayerBackend,
        val listener: PlayerBackendListener,
        var loadJob: Job? = null,
    )

    private val slots = mutableListOf<SlotEntry>()
    private val _state = MutableStateFlow(MultiViewUiState(maxSlots = MAX_SLOTS))
    val state: StateFlow<MultiViewUiState> = _state.asStateFlow()

    private var isReleased = false

    fun setOfflineMediaSourceProvider(provider: OfflineMediaSourceProvider?) {
        offlineMediaSourceProvider = provider
    }

    fun addChannelSlot(
        channel: LiveChannel,
        focusAudio: Boolean = false,
        includeHidden: Boolean = false,
    ): MultiViewSlotState? = addSlot(
        streamId = channel.id,
        kind = StreamKind.LIVE,
        playlistId = channel.playlistId,
        title = channel.name,
        subtitle = channel.categoryName,
        artworkUrl = channel.logoUrl,
        focusAudio = focusAudio,
        includeHidden = includeHidden,
    )

    fun addSlot(
        streamId: String,
        kind: StreamKind = StreamKind.LIVE,
        playlistId: String = "",
        title: String? = null,
        subtitle: String? = null,
        artworkUrl: String? = null,
        focusAudio: Boolean = false,
        includeHidden: Boolean = false,
    ): MultiViewSlotState? {
        if (isReleased || slots.size >= MAX_SLOTS) {
            return null
        }

        val settings = runCatching { engineBridge.getAppSettings() }.getOrNull()
        val minMs = settings?.bufferMinMs ?: ExoPlayerBackend.DEFAULT_BUFFER_MIN_MS
        val maxMs = settings?.bufferMaxMs ?: ExoPlayerBackend.DEFAULT_BUFFER_MAX_MS
        val backend = backendFactory.create(minMs, maxMs)
        val slotId = UUID.randomUUID().toString()
        val cleanArt = PlaybackSanitizer.sanitizeArtworkUrl(artworkUrl)

        val shouldUnmuteNew = slots.isEmpty() || focusAudio
        if (shouldUnmuteNew) {
            muteAllSlotsInternal()
        }
        backend.volume = if (shouldUnmuteNew) 1.0f else 0.0f

        val listener = object : PlayerBackendListener {
            override fun onPlaybackStateChanged(playbackState: Int, isPlaying: Boolean) {
                val newState = when (playbackState) {
                    Player.STATE_BUFFERING -> PlaybackLoadState.Buffering
                    Player.STATE_READY -> PlaybackLoadState.Ready(isPlaying = isPlaying)
                    Player.STATE_ENDED -> PlaybackLoadState.Ready(isPlaying = false)
                    else -> null
                } ?: return
                updateSlot(slotId) { it.copy(loadState = newState) }
            }

            override fun onPlaybackError(code: PlayerErrorCode) {
                updateSlot(slotId) {
                    it.copy(
                        loadState = PlaybackLoadState.Failed(
                            code = code,
                            canRetry = PlaybackSanitizer.canRetry(code),
                        ),
                    )
                }
            }
        }
        backend.addListener(listener)

        val entry = SlotEntry(
            slotId = slotId,
            streamId = streamId,
            playlistId = playlistId,
            kind = kind,
            title = title?.takeIf { it.isNotBlank() } ?: "",
            subtitle = subtitle,
            artworkUrl = cleanArt,
            loadState = PlaybackLoadState.Buffering,
            isMuted = !shouldUnmuteNew,
            isPrimaryAudio = shouldUnmuteNew,
            aspectMode = AspectMode.FIT,
            backend = backend,
            listener = listener,
        )
        slots.add(entry)
        publishState()

        entry.loadJob = scope.launch {
            try {
                val source = withContext(ioDispatcher) {
                    engineBridge.resolvePlaybackSource(
                        streamId = streamId,
                        kind = kind,
                        includeHidden = includeHidden,
                    )
                }
                if (!isActive || isReleased) return@launch
                val currentEntry = slots.firstOrNull { it.slotId == slotId } ?: return@launch

                if (PlaybackSanitizer.resolveRouteKind(source) == PlaybackRouteKind.NETWORK) {
                    PlaybackSanitizer.validateCleartextPolicy(source.uri, source.allowCleartextHttp)
                }

                val resolvedTitle = title?.takeIf { it.isNotBlank() } ?: source.title
                updateSlot(slotId) {
                    it.copy(
                        playlistId = source.playlistId,
                        title = resolvedTitle,
                    )
                }

                val metadata = PlaybackSanitizer.buildSanitizedMediaMetadata(
                    title = resolvedTitle,
                    subtitle = subtitle,
                    artworkUrl = cleanArt,
                )
                currentEntry.backend.volume = if (currentEntry.isMuted) 0.0f else 1.0f
                currentEntry.backend.prepareSource(
                    source = source,
                    metadata = metadata,
                    startPositionMs = 0L,
                    offlineMediaSourceProvider = offlineMediaSourceProvider,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val code = PlaybackSanitizer.mapThrowableToErrorCode(t)
                updateSlot(slotId) {
                    it.copy(
                        loadState = PlaybackLoadState.Failed(
                            code = code,
                            canRetry = PlaybackSanitizer.canRetry(code),
                        ),
                    )
                }
            }
        }

        return _state.value.slots.firstOrNull { it.slotId == slotId }
    }

    /**
     * Atomically focuses audio on [slotId], guaranteeing that every other active slot
     * is muted before [slotId] is unmuted.
     */
    fun focusSlotAudio(slotId: String) {
        val targetIndex = slots.indexOfFirst { it.slotId == slotId }
        if (targetIndex < 0) return

        // Mute all non-target slots first so <= 1 unmuted invariant holds at every instant.
        for (i in slots.indices) {
            if (i != targetIndex) {
                val item = slots[i]
                item.backend.volume = 0.0f
                slots[i] = item.copy(isMuted = true, isPrimaryAudio = false)
            }
        }
        val target = slots[targetIndex]
        target.backend.volume = 1.0f
        slots[targetIndex] = target.copy(isMuted = false, isPrimaryAudio = true)
        publishState()
    }

    fun muteAll() {
        muteAllSlotsInternal()
        publishState()
    }

    fun removeSlot(slotId: String) {
        val index = slots.indexOfFirst { it.slotId == slotId }
        if (index < 0) return
        val removed = slots.removeAt(index)
        releaseEntry(removed)

        if (removed.isPrimaryAudio && slots.isNotEmpty() && slots.none { !it.isMuted }) {
            val promoted = slots[0]
            promoted.backend.volume = 1.0f
            slots[0] = promoted.copy(isMuted = false, isPrimaryAudio = true)
        }
        publishState()
    }

    fun swapSlots(firstSlotId: String, secondSlotId: String): Boolean {
        val firstIndex = slots.indexOfFirst { it.slotId == firstSlotId }
        val secondIndex = slots.indexOfFirst { it.slotId == secondSlotId }
        return swapSlots(firstIndex, secondIndex)
    }

    fun swapSlots(firstIndex: Int, secondIndex: Int): Boolean {
        if (firstIndex !in slots.indices || secondIndex !in slots.indices || firstIndex == secondIndex) {
            return false
        }
        val tmp = slots[firstIndex]
        slots[firstIndex] = slots[secondIndex]
        slots[secondIndex] = tmp
        publishState()
        return true
    }

    fun setSlotAspectMode(slotId: String, aspectMode: AspectMode) {
        updateSlot(slotId) { it.copy(aspectMode = aspectMode) }
    }

    fun attachSlotPlayerView(slotId: String, playerView: PlayerView) {
        val entry = slots.firstOrNull { it.slotId == slotId } ?: return
        entry.backend.attachToPlayerView(playerView, entry.aspectMode)
    }

    fun detachSlotPlayerView(slotId: String, playerView: PlayerView) {
        val entry = slots.firstOrNull { it.slotId == slotId } ?: return
        entry.backend.detachFromPlayerView(playerView)
    }

    /**
     * Releases all Multi-View decoders immediately and promotes [slotId] into the
     * primary app-scoped [PlayerController] in fullscreen mode.
     */
    fun promoteToFullscreen(
        slotId: String,
        playerController: PlayerController,
        includeHidden: Boolean = false,
    ): Boolean {
        val target = slots.firstOrNull { it.slotId == slotId } ?: return false
        val streamId = target.streamId
        val kind = target.kind
        val subtitle = target.subtitle
        val artworkUrl = target.artworkUrl

        closeAll()
        playerController.setFullscreen(true)
        playerController.playStream(
            streamId = streamId,
            kind = kind,
            subtitle = subtitle,
            artworkUrl = artworkUrl,
            includeHidden = includeHidden,
        )
        return true
    }

    fun closeAll() {
        val snapshot = slots.toList()
        slots.clear()
        snapshot.forEach { releaseEntry(it) }
        publishState()
    }

    fun release() {
        if (isReleased) return
        isReleased = true
        closeAll()
    }

    private fun muteAllSlotsInternal() {
        for (i in slots.indices) {
            val item = slots[i]
            item.backend.volume = 0.0f
            if (!item.isMuted || item.isPrimaryAudio) {
                slots[i] = item.copy(isMuted = true, isPrimaryAudio = false)
            }
        }
    }

    private inline fun updateSlot(slotId: String, transform: (SlotEntry) -> SlotEntry) {
        val idx = slots.indexOfFirst { it.slotId == slotId }
        if (idx < 0) return
        slots[idx] = transform(slots[idx])
        publishState()
    }

    private fun releaseEntry(entry: SlotEntry) {
        entry.loadJob?.cancel()
        entry.loadJob = null
        entry.backend.removeListener(entry.listener)
        entry.backend.release()
    }

    private fun publishState() {
        val uiSlots = slots.mapIndexed { index, entry ->
            MultiViewSlotState(
                slotId = entry.slotId,
                index = index,
                streamId = entry.streamId,
                playlistId = entry.playlistId,
                kind = entry.kind,
                title = entry.title,
                subtitle = entry.subtitle,
                artworkUrl = entry.artworkUrl,
                loadState = entry.loadState,
                isMuted = entry.isMuted,
                isPrimaryAudio = entry.isPrimaryAudio,
                aspectMode = entry.aspectMode,
            )
        }
        val activeAudioSlotId = uiSlots.firstOrNull { !it.isMuted }?.slotId
        _state.value = MultiViewUiState(
            slots = uiSlots,
            activeAudioSlotId = activeAudioSlotId,
            maxSlots = MAX_SLOTS,
            isAtCapacity = uiSlots.size >= MAX_SLOTS,
        )
    }

    companion object {
        const val MAX_SLOTS = 4
    }
}
