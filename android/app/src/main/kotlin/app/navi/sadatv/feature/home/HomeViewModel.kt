package app.navi.sadatv.feature.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.navi.sadatv.core.ErrorSanitizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.tivi_core.ChannelNowNext
import uniffi.tivi_core.ContinueWatchingItem
import uniffi.tivi_core.EpgProgram
import uniffi.tivi_core.LiveChannel
import uniffi.tivi_core.PlaylistSummary
import uniffi.tivi_core.RecentChannelItem
import uniffi.tivi_core.StreamKind
import uniffi.tivi_core.TiviEngineInterface
import uniffi.tivi_core.VodMovie
import uniffi.tivi_core.VodSortOrder

interface HomeRepository {
    suspend fun listPlaylists(): List<PlaylistSummary>
    suspend fun listContinueWatching(includeHidden: Boolean = false, limit: UInt = 20u): List<ContinueWatchingItem>
    suspend fun listFavoriteChannels(includeHidden: Boolean = false): List<LiveChannel>
    suspend fun listRecentLiveChannels(
        includeHidden: Boolean = false,
        nowTs: Long,
        limit: UInt = 20u,
    ): List<RecentChannelItem>

    suspend fun queryNewlyAddedVod(includeHidden: Boolean = false, limit: UInt = 15u): List<VodMovie>
    suspend fun getNowNext(channelIds: List<String>, nowTs: Long): List<ChannelNowNext>
    suspend fun setFavorite(playlistId: String, streamId: String, isFavorite: Boolean)
}

class RustHomeRepository(
    private val engine: TiviEngineInterface,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : HomeRepository {

    override suspend fun listPlaylists(): List<PlaylistSummary> =
        withContext(ioDispatcher) { engine.listPlaylists() }

    override suspend fun listContinueWatching(
        includeHidden: Boolean,
        limit: UInt,
    ): List<ContinueWatchingItem> = withContext(ioDispatcher) {
        engine.listContinueWatching(includeHidden = includeHidden, limit = limit)
    }

    override suspend fun listFavoriteChannels(includeHidden: Boolean): List<LiveChannel> =
        withContext(ioDispatcher) {
            engine.listFavoriteChannels(includeHidden = includeHidden)
        }

    override suspend fun listRecentLiveChannels(
        includeHidden: Boolean,
        nowTs: Long,
        limit: UInt,
    ): List<RecentChannelItem> = withContext(ioDispatcher) {
        engine.listRecentLiveChannels(
            includeHidden = includeHidden,
            nowTs = nowTs,
            limit = limit,
        )
    }

    override suspend fun queryNewlyAddedVod(
        includeHidden: Boolean,
        limit: UInt,
    ): List<VodMovie> = withContext(ioDispatcher) {
        engine.queryVodMovies(
            playlistId = null,
            categoryId = null,
            includeHidden = includeHidden,
            sort = VodSortOrder.ADDED_DESC,
            limit = limit,
            offset = 0u,
        )
    }

    override suspend fun getNowNext(channelIds: List<String>, nowTs: Long): List<ChannelNowNext> {
        if (channelIds.isEmpty()) return emptyList()
        return withContext(ioDispatcher) {
            engine.getNowNext(channelIds = channelIds, nowTs = nowTs)
        }
    }

    override suspend fun setFavorite(playlistId: String, streamId: String, isFavorite: Boolean) {
        withContext(ioDispatcher) {
            engine.setFavorite(
                playlistId = playlistId,
                streamId = streamId,
                kind = StreamKind.LIVE,
                isFavorite = isFavorite,
            )
        }
    }
}

data class OnNowHighlight(
    val channel: LiveChannel,
    val program: EpgProgram,
)

data class HomeUiState(
    val isLoading: Boolean = false,
    val isRefreshing: Boolean = false,
    val hasPlaylists: Boolean = false,
    val continueWatching: List<ContinueWatchingItem> = emptyList(),
    val favoriteChannels: List<LiveChannel> = emptyList(),
    val favoriteNowNextByChannelId: Map<String, ChannelNowNext> = emptyMap(),
    val recentChannels: List<RecentChannelItem> = emptyList(),
    val onNowHighlights: List<OnNowHighlight> = emptyList(),
    val newlyAddedVod: List<VodMovie> = emptyList(),
    val nowTs: Long = 0L,
    val errorBanner: String? = null,
) {
    val isAllContentEmpty: Boolean
        get() = continueWatching.isEmpty() &&
            favoriteChannels.isEmpty() &&
            recentChannels.isEmpty() &&
            onNowHighlights.isEmpty() &&
            newlyAddedVod.isEmpty()
}

sealed interface HomeAction {
    data object Refresh : HomeAction
    data class ResumeContinueWatching(val item: ContinueWatchingItem) : HomeAction
    data class PlayChannel(val channel: LiveChannel, val sourceChannels: List<LiveChannel> = emptyList()) : HomeAction
    data class ToggleFavorite(val channel: LiveChannel) : HomeAction
    data class OpenMovie(val movie: VodMovie) : HomeAction
    data object DismissError : HomeAction
}

sealed interface HomeEffect {
    data class LaunchContinueWatching(val item: ContinueWatchingItem) : HomeEffect
    data class LaunchChannels(val channels: List<LiveChannel>, val startIndex: Int) : HomeEffect
    data class OpenMovieDetail(val movieId: String) : HomeEffect
}

object HomeProgressMath {
    fun watchProgress(positionMs: Long, durationMs: Long): Float {
        if (durationMs <= 0L || positionMs <= 0L) return 0f
        return (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
    }

    fun programProgress(startTs: Long, endTs: Long, nowTs: Long): Float {
        val duration = (endTs - startTs).coerceAtLeast(1L)
        if (nowTs <= startTs) return 0f
        if (nowTs >= endTs) return 1f
        return ((nowTs - startTs).toFloat() / duration.toFloat()).coerceIn(0f, 1f)
    }
}

class HomeViewModel(
    private val repository: HomeRepository,
    private val clockNowSecs: () -> Long = { System.currentTimeMillis() / 1_000L },
    private val includeHidden: Boolean = false,
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        HomeUiState(nowTs = clockNowSecs()),
    )
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<HomeEffect>(extraBufferCapacity = 8)
    val effects: SharedFlow<HomeEffect> = _effects.asSharedFlow()

    private var refreshJob: Job? = null

    init {
        refresh(initial = true)
    }

    fun onAction(action: HomeAction) {
        when (action) {
            is HomeAction.Refresh -> refresh(initial = _uiState.value.isAllContentEmpty)
            is HomeAction.ResumeContinueWatching -> {
                _effects.tryEmit(HomeEffect.LaunchContinueWatching(action.item))
            }
            is HomeAction.PlayChannel -> {
                val list = action.sourceChannels.ifEmpty { listOf(action.channel) }
                val idx = list.indexOfFirst { it.id == action.channel.id }
                if (idx >= 0) {
                    _effects.tryEmit(HomeEffect.LaunchChannels(list, idx))
                } else {
                    _effects.tryEmit(HomeEffect.LaunchChannels(listOf(action.channel), 0))
                }
            }
            is HomeAction.ToggleFavorite -> toggleFavorite(action.channel)
            is HomeAction.OpenMovie -> {
                _effects.tryEmit(HomeEffect.OpenMovieDetail(action.movie.id))
            }
            is HomeAction.DismissError -> _uiState.update { it.copy(errorBanner = null) }
        }
    }

    fun refreshAfterPlayback() {
        refresh(initial = false)
    }

    private fun refresh(initial: Boolean) {
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isLoading = initial && it.isAllContentEmpty,
                    isRefreshing = !initial || !it.isAllContentEmpty,
                    errorBanner = null,
                )
            }
            try {
                val nowTs = clockNowSecs()
                val snapshot = coroutineScope {
                    val playlistsDeferred = async { repository.listPlaylists() }
                    val continueDeferred = async {
                        repository.listContinueWatching(
                            includeHidden = includeHidden,
                            limit = CONTINUE_WATCHING_LIMIT,
                        )
                    }
                    val favoritesDeferred = async {
                        repository.listFavoriteChannels(includeHidden = includeHidden)
                    }
                    val recentDeferred = async {
                        repository.listRecentLiveChannels(
                            includeHidden = includeHidden,
                            nowTs = nowTs,
                            limit = RECENT_CHANNELS_LIMIT,
                        )
                    }
                    val vodDeferred = async {
                        repository.queryNewlyAddedVod(
                            includeHidden = includeHidden,
                            limit = NEWLY_ADDED_VOD_LIMIT,
                        )
                    }
                    HomeSnapshot(
                        playlists = playlistsDeferred.await(),
                        continueWatching = continueDeferred.await(),
                        favorites = favoritesDeferred.await(),
                        recentChannels = recentDeferred.await(),
                        newlyAddedVod = vodDeferred.await(),
                    )
                }

                val favNowNext = if (snapshot.favorites.isNotEmpty()) {
                    runCatching {
                        repository.getNowNext(
                            channelIds = snapshot.favorites.take(NOW_NEXT_FAV_LIMIT).map { it.id },
                            nowTs = nowTs,
                        ).associateBy { it.channelId }
                    }.getOrDefault(emptyMap())
                } else {
                    emptyMap()
                }

                val onNowHighlights = buildOnNowHighlights(
                    favorites = snapshot.favorites,
                    favNowNext = favNowNext,
                    recentChannels = snapshot.recentChannels,
                )

                _uiState.update {
                    it.copy(
                        isLoading = false,
                        isRefreshing = false,
                        hasPlaylists = snapshot.playlists.isNotEmpty(),
                        continueWatching = snapshot.continueWatching,
                        favoriteChannels = snapshot.favorites,
                        favoriteNowNextByChannelId = favNowNext,
                        recentChannels = snapshot.recentChannels,
                        onNowHighlights = onNowHighlights,
                        newlyAddedVod = snapshot.newlyAddedVod,
                        nowTs = nowTs,
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        isRefreshing = false,
                        errorBanner = ErrorSanitizer.toUserMessage(t),
                    )
                }
            }
        }
    }

    private fun toggleFavorite(channel: LiveChannel) {
        val targetFav = !channel.isFavorite
        val previousFavorites = _uiState.value.favoriteChannels
        val previousRecent = _uiState.value.recentChannels

        _uiState.update { state ->
            val updatedFavorites = if (targetFav) {
                if (state.favoriteChannels.any { it.id == channel.id }) {
                    state.favoriteChannels.map {
                        if (it.id == channel.id) it.copy(isFavorite = true) else it
                    }
                } else {
                    listOf(channel.copy(isFavorite = true)) + state.favoriteChannels
                }
            } else {
                state.favoriteChannels.filterNot { it.id == channel.id }
            }
            val updatedRecent = state.recentChannels.map { recent ->
                if (recent.channel.id == channel.id) {
                    recent.copy(channel = recent.channel.copy(isFavorite = targetFav))
                } else {
                    recent
                }
            }
            state.copy(
                favoriteChannels = updatedFavorites,
                recentChannels = updatedRecent,
            )
        }

        viewModelScope.launch {
            try {
                repository.setFavorite(
                    playlistId = channel.playlistId,
                    streamId = channel.id,
                    isFavorite = targetFav,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _uiState.update { state ->
                    state.copy(
                        favoriteChannels = previousFavorites,
                        recentChannels = previousRecent,
                        errorBanner = ErrorSanitizer.toUserMessage(t),
                    )
                }
            }
        }
    }

    private fun buildOnNowHighlights(
        favorites: List<LiveChannel>,
        favNowNext: Map<String, ChannelNowNext>,
        recentChannels: List<RecentChannelItem>,
    ): List<OnNowHighlight> {
        val seenChannelIds = HashSet<String>()
        val highlights = ArrayList<OnNowHighlight>(ON_NOW_HIGHLIGHT_LIMIT)

        for (recent in recentChannels) {
            val program = recent.nowProgram ?: continue
            if (seenChannelIds.add(recent.channel.id)) {
                highlights.add(OnNowHighlight(channel = recent.channel, program = program))
                if (highlights.size >= ON_NOW_HIGHLIGHT_LIMIT) return highlights
            }
        }
        for (channel in favorites) {
            val program = favNowNext[channel.id]?.now ?: continue
            if (seenChannelIds.add(channel.id)) {
                highlights.add(OnNowHighlight(channel = channel, program = program))
                if (highlights.size >= ON_NOW_HIGHLIGHT_LIMIT) return highlights
            }
        }
        return highlights
    }

    private data class HomeSnapshot(
        val playlists: List<PlaylistSummary>,
        val continueWatching: List<ContinueWatchingItem>,
        val favorites: List<LiveChannel>,
        val recentChannels: List<RecentChannelItem>,
        val newlyAddedVod: List<VodMovie>,
    )

    companion object {
        const val CONTINUE_WATCHING_LIMIT = 20u
        const val RECENT_CHANNELS_LIMIT = 20u
        const val NEWLY_ADDED_VOD_LIMIT = 15u
        const val NOW_NEXT_FAV_LIMIT = 30
        const val ON_NOW_HIGHLIGHT_LIMIT = 15
    }
}
