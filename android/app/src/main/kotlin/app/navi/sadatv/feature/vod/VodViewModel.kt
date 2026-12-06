package app.navi.sadatv.feature.vod

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.navi.sadatv.core.ErrorSanitizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.tivi_core.CategoryItem
import uniffi.tivi_core.DownloadSyncRule
import uniffi.tivi_core.PlaylistSummary
import uniffi.tivi_core.StreamKind
import uniffi.tivi_core.TiviEngineInterface
import uniffi.tivi_core.VodEpisode
import uniffi.tivi_core.VodMovie
import uniffi.tivi_core.VodSeries
import uniffi.tivi_core.VodSeriesDetail
import uniffi.tivi_core.VodSortOrder

interface VodRepository {
    suspend fun listPlaylists(): List<PlaylistSummary>

    suspend fun listCategories(
        playlistId: String?,
        kind: StreamKind,
        includeHidden: Boolean = false,
    ): List<CategoryItem>

    suspend fun queryVodMovies(
        playlistId: String?,
        categoryId: String?,
        includeHidden: Boolean,
        sort: VodSortOrder,
        limit: UInt,
        offset: UInt,
    ): List<VodMovie>

    suspend fun queryVodSeries(
        playlistId: String?,
        categoryId: String?,
        includeHidden: Boolean,
        sort: VodSortOrder,
        limit: UInt,
        offset: UInt,
    ): List<VodSeries>

    suspend fun getVodMovieDetail(
        movieId: String,
        fetchRemote: Boolean = true,
    ): VodMovie

    suspend fun getVodSeriesDetail(
        seriesId: String,
        fetchRemote: Boolean = true,
    ): VodSeriesDetail

    suspend fun setFavorite(
        playlistId: String,
        streamId: String,
        kind: StreamKind,
        isFavorite: Boolean,
    )

    suspend fun upsertDownloadSyncRule(rule: DownloadSyncRule)
}

class RustVodRepository(
    private val engine: TiviEngineInterface,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : VodRepository {
    override suspend fun listPlaylists(): List<PlaylistSummary> =
        withContext(ioDispatcher) { engine.listPlaylists() }

    override suspend fun listCategories(
        playlistId: String?,
        kind: StreamKind,
        includeHidden: Boolean,
    ): List<CategoryItem> = withContext(ioDispatcher) {
        engine.listCategories(playlistId, kind, includeHidden)
    }

    override suspend fun queryVodMovies(
        playlistId: String?,
        categoryId: String?,
        includeHidden: Boolean,
        sort: VodSortOrder,
        limit: UInt,
        offset: UInt,
    ): List<VodMovie> = withContext(ioDispatcher) {
        engine.queryVodMovies(
            playlistId = playlistId,
            categoryId = categoryId,
            includeHidden = includeHidden,
            sort = sort,
            limit = limit,
            offset = offset,
        )
    }

    override suspend fun queryVodSeries(
        playlistId: String?,
        categoryId: String?,
        includeHidden: Boolean,
        sort: VodSortOrder,
        limit: UInt,
        offset: UInt,
    ): List<VodSeries> = withContext(ioDispatcher) {
        engine.queryVodSeries(
            playlistId = playlistId,
            categoryId = categoryId,
            includeHidden = includeHidden,
            sort = sort,
            limit = limit,
            offset = offset,
        )
    }

    override suspend fun getVodMovieDetail(
        movieId: String,
        fetchRemote: Boolean,
    ): VodMovie = withContext(ioDispatcher) {
        engine.getVodMovieDetail(movieId, fetchRemote)
    }

    override suspend fun getVodSeriesDetail(
        seriesId: String,
        fetchRemote: Boolean,
    ): VodSeriesDetail = withContext(ioDispatcher) {
        engine.getVodSeriesDetail(seriesId, fetchRemote)
    }

    override suspend fun setFavorite(
        playlistId: String,
        streamId: String,
        kind: StreamKind,
        isFavorite: Boolean,
    ) {
        withContext(ioDispatcher) {
            engine.setFavorite(playlistId, streamId, kind, isFavorite)
        }
    }

    override suspend fun upsertDownloadSyncRule(rule: DownloadSyncRule) {
        withContext(ioDispatcher) {
            engine.upsertDownloadSyncRule(rule)
        }
    }
}

object VodProgressMath {
    const val MIN_RESUME_THRESHOLD_MS = 5_000L

    fun effectiveDurationMs(durationMs: Long, durationSecs: Long?): Long {
        if (durationMs > 0L) return durationMs
        val secs = durationSecs ?: return 0L
        return if (secs > 0L) secs * 1_000L else 0L
    }

    fun resumeFraction(
        resumePositionMs: Long,
        durationMs: Long,
        durationSecs: Long? = null,
    ): Float {
        if (resumePositionMs <= 0L) return 0f
        val effective = effectiveDurationMs(durationMs, durationSecs)
        if (effective <= 0L) return 0f
        return (resumePositionMs.toFloat() / effective.toFloat()).coerceIn(0f, 1f)
    }

    fun hasActiveResume(
        resumePositionMs: Long,
        isWatched: Boolean,
    ): Boolean = !isWatched && resumePositionMs >= MIN_RESUME_THRESHOLD_MS

    fun formatDurationMs(durationMs: Long): String? {
        if (durationMs <= 0L) return null
        val totalMinutes = ((durationMs + 30_000L) / 60_000L).coerceAtLeast(1L)
        val hours = totalMinutes / 60L
        val minutes = totalMinutes % 60L
        return when {
            hours > 0L && minutes > 0L -> "${hours}h ${minutes}m"
            hours > 0L -> "${hours}h"
            else -> "${minutes}m"
        }
    }

    fun formatRemainingLabel(
        resumePositionMs: Long,
        durationMs: Long,
        durationSecs: Long? = null,
    ): String? {
        val effective = effectiveDurationMs(durationMs, durationSecs)
        if (effective <= 0L || resumePositionMs <= 0L) return null
        val remainingMs = (effective - resumePositionMs).coerceAtLeast(0L)
        if (remainingMs == 0L) return null
        val formatted = formatDurationMs(remainingMs) ?: return null
        return "$formatted left"
    }
}

enum class VodCatalogMode {
    MOVIES,
    SERIES,
}

data class VodCatalogUiState(
    val mode: VodCatalogMode = VodCatalogMode.MOVIES,
    val playlists: List<PlaylistSummary> = emptyList(),
    val selectedPlaylistId: String? = null,
    val categories: List<CategoryItem> = emptyList(),
    val selectedCategoryId: String? = null,
    val sortOrder: VodSortOrder = VodSortOrder.DEFAULT,
    val movies: List<VodMovie> = emptyList(),
    val series: List<VodSeries> = emptyList(),
    val isLoading: Boolean = false,
    val isLoadingMore: Boolean = false,
    val hasMore: Boolean = false,
    val errorBanner: String? = null,
) {
    val isEmpty: Boolean
        get() = when (mode) {
            VodCatalogMode.MOVIES -> movies.isEmpty()
            VodCatalogMode.SERIES -> series.isEmpty()
        }
}

sealed interface VodCatalogAction {
    data object Refresh : VodCatalogAction
    data class SetMode(val mode: VodCatalogMode) : VodCatalogAction
    data class SelectPlaylist(val playlistId: String?) : VodCatalogAction
    data class SelectCategory(val categoryId: String?) : VodCatalogAction
    data class SelectSortOrder(val sortOrder: VodSortOrder) : VodCatalogAction
    data object LoadMore : VodCatalogAction
    data object DismissError : VodCatalogAction
}

class VodCatalogViewModel(
    private val repository: VodRepository,
    initialMode: VodCatalogMode = VodCatalogMode.MOVIES,
    private val includeHidden: Boolean = false,
) : ViewModel() {

    private val _uiState = MutableStateFlow(VodCatalogUiState(mode = initialMode))
    val uiState: StateFlow<VodCatalogUiState> = _uiState.asStateFlow()

    private var loadJob: Job? = null

    init {
        refreshAll()
    }

    fun onAction(action: VodCatalogAction) {
        when (action) {
            is VodCatalogAction.Refresh -> refreshAll()
            is VodCatalogAction.SetMode -> {
                if (_uiState.value.mode == action.mode) return
                _uiState.update {
                    it.copy(
                        mode = action.mode,
                        selectedCategoryId = null,
                        movies = emptyList(),
                        series = emptyList(),
                        hasMore = false,
                    )
                }
                reloadCategoriesAndFirstPage()
            }
            is VodCatalogAction.SelectPlaylist -> {
                if (_uiState.value.selectedPlaylistId == action.playlistId) return
                _uiState.update {
                    it.copy(
                        selectedPlaylistId = action.playlistId,
                        selectedCategoryId = null,
                    )
                }
                reloadCategoriesAndFirstPage()
            }
            is VodCatalogAction.SelectCategory -> {
                if (_uiState.value.selectedCategoryId == action.categoryId) return
                _uiState.update { it.copy(selectedCategoryId = action.categoryId) }
                loadFirstPage()
            }
            is VodCatalogAction.SelectSortOrder -> {
                if (_uiState.value.sortOrder == action.sortOrder) return
                _uiState.update { it.copy(sortOrder = action.sortOrder) }
                loadFirstPage()
            }
            is VodCatalogAction.LoadMore -> loadNextPage()
            is VodCatalogAction.DismissError -> _uiState.update { it.copy(errorBanner = null) }
        }
    }

    private fun categoryKindForMode(mode: VodCatalogMode): StreamKind =
        if (mode == VodCatalogMode.MOVIES) StreamKind.MOVIE else StreamKind.SERIES

    private fun refreshAll() {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, isLoadingMore = false, errorBanner = null) }
            try {
                val state = _uiState.value
                val playlists = repository.listPlaylists()
                val categories = repository.listCategories(
                    playlistId = state.selectedPlaylistId,
                    kind = categoryKindForMode(state.mode),
                    includeHidden = includeHidden,
                )
                val validCategoryId = state.selectedCategoryId?.takeIf { catId ->
                    categories.any { it.id == catId }
                }
                val updatedState = state.copy(
                    playlists = playlists,
                    categories = categories,
                    selectedCategoryId = validCategoryId,
                )
                _uiState.value = updatedState
                fetchAndApplyPage(updatedState, offset = 0u, append = false)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        isLoadingMore = false,
                        errorBanner = ErrorSanitizer.toUserMessage(t),
                    )
                }
            }
        }
    }

    private fun reloadCategoriesAndFirstPage() {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, isLoadingMore = false, errorBanner = null) }
            try {
                val state = _uiState.value
                val categories = repository.listCategories(
                    playlistId = state.selectedPlaylistId,
                    kind = categoryKindForMode(state.mode),
                    includeHidden = includeHidden,
                )
                val updatedState = state.copy(categories = categories)
                _uiState.value = updatedState
                fetchAndApplyPage(updatedState, offset = 0u, append = false)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        isLoadingMore = false,
                        errorBanner = ErrorSanitizer.toUserMessage(t),
                    )
                }
            }
        }
    }

    private fun loadFirstPage() {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, isLoadingMore = false, errorBanner = null) }
            try {
                fetchAndApplyPage(_uiState.value, offset = 0u, append = false)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        isLoadingMore = false,
                        errorBanner = ErrorSanitizer.toUserMessage(t),
                    )
                }
            }
        }
    }

    private fun loadNextPage() {
        val state = _uiState.value
        if (state.isLoading || state.isLoadingMore || !state.hasMore) return

        val offset = when (state.mode) {
            VodCatalogMode.MOVIES -> state.movies.size.toUInt()
            VodCatalogMode.SERIES -> state.series.size.toUInt()
        }

        loadJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoadingMore = true, errorBanner = null) }
            try {
                fetchAndApplyPage(state, offset = offset, append = true)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isLoadingMore = false,
                        errorBanner = ErrorSanitizer.toUserMessage(t),
                    )
                }
            }
        }
    }

    private suspend fun fetchAndApplyPage(
        state: VodCatalogUiState,
        offset: UInt,
        append: Boolean,
    ) {
        when (state.mode) {
            VodCatalogMode.MOVIES -> {
                val batch = repository.queryVodMovies(
                    playlistId = state.selectedPlaylistId,
                    categoryId = state.selectedCategoryId,
                    includeHidden = includeHidden,
                    sort = state.sortOrder,
                    limit = PAGE_SIZE,
                    offset = offset,
                )
                _uiState.update { current ->
                    val merged = if (append) {
                        (current.movies + batch).distinctBy { it.id }
                    } else {
                        batch
                    }
                    current.copy(
                        movies = merged,
                        series = emptyList(),
                        hasMore = batch.size.toUInt() >= PAGE_SIZE,
                        isLoading = false,
                        isLoadingMore = false,
                    )
                }
            }
            VodCatalogMode.SERIES -> {
                val batch = repository.queryVodSeries(
                    playlistId = state.selectedPlaylistId,
                    categoryId = state.selectedCategoryId,
                    includeHidden = includeHidden,
                    sort = state.sortOrder,
                    limit = PAGE_SIZE,
                    offset = offset,
                )
                _uiState.update { current ->
                    val merged = if (append) {
                        (current.series + batch).distinctBy { it.id }
                    } else {
                        batch
                    }
                    current.copy(
                        series = merged,
                        movies = emptyList(),
                        hasMore = batch.size.toUInt() >= PAGE_SIZE,
                        isLoading = false,
                        isLoadingMore = false,
                    )
                }
            }
        }
    }

    companion object {
        const val PAGE_SIZE: UInt = 60u
    }
}

data class VodMovieDetailUi(
    val movie: VodMovie,
    val resumeProgress: Float,
    val hasResume: Boolean,
    val isWatched: Boolean,
    val isDownloaded: Boolean,
    val isFavorite: Boolean,
    val durationLabel: String?,
    val remainingLabel: String?,
)

data class VodEpisodeUiItem(
    val episode: VodEpisode,
    val resumeProgress: Float,
    val hasResume: Boolean,
    val isWatched: Boolean,
    val isDownloaded: Boolean,
    val durationLabel: String?,
    val remainingLabel: String?,
)

data class SeriesAutoDownloadRuleState(
    val enabled: Boolean = false,
    val keepUnwatchedCount: Int = 3,
    val deleteWatched: Boolean = true,
    val wifiOnly: Boolean = true,
    val isSheetOpen: Boolean = false,
    val isSaving: Boolean = false,
)

data class VodDetailUiState(
    val itemId: String = "",
    val itemKind: StreamKind = StreamKind.MOVIE,
    val isLoading: Boolean = false,
    val isTogglingFavorite: Boolean = false,
    val movieDetail: VodMovieDetailUi? = null,
    val series: VodSeries? = null,
    val allEpisodes: List<VodEpisode> = emptyList(),
    val seasons: List<Int> = emptyList(),
    val selectedSeason: Int? = null,
    val visibleEpisodes: List<VodEpisodeUiItem> = emptyList(),
    val nextPlayableEpisode: VodEpisodeUiItem? = null,
    val isFavorite: Boolean = false,
    val autoDownloadRule: SeriesAutoDownloadRuleState = SeriesAutoDownloadRuleState(),
    val errorBanner: String? = null,
    val statusMessage: String? = null,
)

sealed interface VodDetailAction {
    data object Refresh : VodDetailAction
    data class SelectSeason(val seasonNumber: Int) : VodDetailAction
    data object ToggleFavorite : VodDetailAction
    data object OpenAutoDownloadSheet : VodDetailAction
    data object CloseAutoDownloadSheet : VodDetailAction
    data class SetRuleEnabled(val enabled: Boolean) : VodDetailAction
    data class SetRuleKeepUnwatchedCount(val count: Int) : VodDetailAction
    data class SetRuleDeleteWatched(val deleteWatched: Boolean) : VodDetailAction
    data class SetRuleWifiOnly(val wifiOnly: Boolean) : VodDetailAction
    data object SaveAutoDownloadRule : VodDetailAction
    data object DismissError : VodDetailAction
    data object DismissStatusMessage : VodDetailAction
}

class VodDetailViewModel(
    private val repository: VodRepository,
    private val itemId: String,
    private val itemKind: StreamKind,
    private val clockNowSecs: () -> Long = { System.currentTimeMillis() / 1_000L },
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        VodDetailUiState(
            itemId = itemId,
            itemKind = itemKind,
        ),
    )
    val uiState: StateFlow<VodDetailUiState> = _uiState.asStateFlow()

    private var loadJob: Job? = null

    init {
        loadDetail()
    }

    fun onAction(action: VodDetailAction) {
        when (action) {
            is VodDetailAction.Refresh -> loadDetail()
            is VodDetailAction.SelectSeason -> selectSeason(action.seasonNumber)
            is VodDetailAction.ToggleFavorite -> toggleFavorite()
            is VodDetailAction.OpenAutoDownloadSheet -> {
                _uiState.update {
                    it.copy(autoDownloadRule = it.autoDownloadRule.copy(isSheetOpen = true))
                }
            }
            is VodDetailAction.CloseAutoDownloadSheet -> {
                _uiState.update {
                    it.copy(autoDownloadRule = it.autoDownloadRule.copy(isSheetOpen = false))
                }
            }
            is VodDetailAction.SetRuleEnabled -> {
                _uiState.update {
                    it.copy(autoDownloadRule = it.autoDownloadRule.copy(enabled = action.enabled))
                }
            }
            is VodDetailAction.SetRuleKeepUnwatchedCount -> {
                val clamped = action.count.coerceIn(1, MAX_KEEP_UNWATCHED)
                _uiState.update {
                    it.copy(autoDownloadRule = it.autoDownloadRule.copy(keepUnwatchedCount = clamped))
                }
            }
            is VodDetailAction.SetRuleDeleteWatched -> {
                _uiState.update {
                    it.copy(autoDownloadRule = it.autoDownloadRule.copy(deleteWatched = action.deleteWatched))
                }
            }
            is VodDetailAction.SetRuleWifiOnly -> {
                _uiState.update {
                    it.copy(autoDownloadRule = it.autoDownloadRule.copy(wifiOnly = action.wifiOnly))
                }
            }
            is VodDetailAction.SaveAutoDownloadRule -> saveAutoDownloadRule()
            is VodDetailAction.DismissError -> _uiState.update { it.copy(errorBanner = null) }
            is VodDetailAction.DismissStatusMessage -> _uiState.update { it.copy(statusMessage = null) }
        }
    }

    private fun loadDetail() {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, errorBanner = null) }
            try {
                when (itemKind) {
                    StreamKind.SERIES, StreamKind.EPISODE -> loadSeriesDetail()
                    else -> loadMovieDetail()
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        errorBanner = ErrorSanitizer.toUserMessage(t),
                    )
                }
            }
        }
    }

    private suspend fun loadMovieDetail() {
        var remoteError: Throwable? = null
        val movie = try {
            repository.getVodMovieDetail(itemId, fetchRemote = true)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            remoteError = t
            runCatching { repository.getVodMovieDetail(itemId, fetchRemote = false) }
                .getOrElse { throw t }
        }

        val detailUi = projectMovieDetail(movie)
        _uiState.update {
            it.copy(
                isLoading = false,
                movieDetail = detailUi,
                series = null,
                allEpisodes = emptyList(),
                seasons = emptyList(),
                selectedSeason = null,
                visibleEpisodes = emptyList(),
                nextPlayableEpisode = null,
                isFavorite = movie.isFavorite,
                errorBanner = remoteError?.let { err -> ErrorSanitizer.toUserMessage(err) },
            )
        }
    }

    private suspend fun loadSeriesDetail() {
        var remoteError: Throwable? = null
        val detail = try {
            repository.getVodSeriesDetail(itemId, fetchRemote = true)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            remoteError = t
            runCatching { repository.getVodSeriesDetail(itemId, fetchRemote = false) }
                .getOrElse { throw t }
        }

        val sortedEpisodes = detail.episodes.sortedWith(
            compareBy<VodEpisode> { it.seasonNumber }.thenBy { it.episodeNumber },
        )
        val seasons = sortedEpisodes.map { it.seasonNumber }.distinct().sorted()
        val existingSelection = _uiState.value.selectedSeason
        val selectedSeason = when {
            existingSelection != null && existingSelection in seasons -> existingSelection
            else -> pickInitialSeason(sortedEpisodes, seasons)
        }
        val visibleEpisodes = projectEpisodesForSeason(sortedEpisodes, selectedSeason)
        val nextEpisode = pickNextPlayableEpisode(sortedEpisodes)
        val ruleState = detail.syncRule?.let { rule ->
            SeriesAutoDownloadRuleState(
                enabled = rule.enabled,
                keepUnwatchedCount = rule.keepUnwatchedCount.toInt().coerceIn(1, MAX_KEEP_UNWATCHED),
                deleteWatched = rule.deleteWatched,
                wifiOnly = rule.wifiOnly,
                isSheetOpen = _uiState.value.autoDownloadRule.isSheetOpen,
                isSaving = false,
            )
        } ?: SeriesAutoDownloadRuleState(
            isSheetOpen = _uiState.value.autoDownloadRule.isSheetOpen,
        )

        _uiState.update {
            it.copy(
                isLoading = false,
                movieDetail = null,
                series = detail.series,
                allEpisodes = sortedEpisodes,
                seasons = seasons,
                selectedSeason = selectedSeason,
                visibleEpisodes = visibleEpisodes,
                nextPlayableEpisode = nextEpisode,
                isFavorite = detail.series.isFavorite,
                autoDownloadRule = ruleState,
                errorBanner = remoteError?.let { err -> ErrorSanitizer.toUserMessage(err) },
            )
        }
    }

    private fun selectSeason(seasonNumber: Int) {
        val state = _uiState.value
        if (state.selectedSeason == seasonNumber) return
        if (state.seasons.isNotEmpty() && seasonNumber !in state.seasons) return
        _uiState.update { current ->
            current.copy(
                selectedSeason = seasonNumber,
                visibleEpisodes = projectEpisodesForSeason(current.allEpisodes, seasonNumber),
            )
        }
    }

    private fun toggleFavorite() {
        val state = _uiState.value
        if (state.isTogglingFavorite) return

        val (playlistId, streamId, kind) = when (itemKind) {
            StreamKind.SERIES -> {
                val s = state.series ?: return
                Triple(s.playlistId, s.id, StreamKind.SERIES)
            }
            else -> {
                val m = state.movieDetail?.movie ?: return
                Triple(m.playlistId, m.id, StreamKind.MOVIE)
            }
        }

        val previousFav = state.isFavorite
        val targetFav = !previousFav

        _uiState.update { current ->
            current.copy(
                isFavorite = targetFav,
                isTogglingFavorite = true,
                movieDetail = current.movieDetail?.let { md ->
                    md.copy(
                        movie = md.movie.copy(isFavorite = targetFav),
                        isFavorite = targetFav,
                    )
                },
                series = current.series?.copy(isFavorite = targetFav),
            )
        }

        viewModelScope.launch {
            try {
                repository.setFavorite(playlistId, streamId, kind, targetFav)
                _uiState.update { it.copy(isTogglingFavorite = false) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _uiState.update { current ->
                    current.copy(
                        isFavorite = previousFav,
                        isTogglingFavorite = false,
                        movieDetail = current.movieDetail?.let { md ->
                            md.copy(
                                movie = md.movie.copy(isFavorite = previousFav),
                                isFavorite = previousFav,
                            )
                        },
                        series = current.series?.copy(isFavorite = previousFav),
                        errorBanner = ErrorSanitizer.toUserMessage(t),
                    )
                }
            }
        }
    }

    private fun saveAutoDownloadRule() {
        val state = _uiState.value
        val series = state.series ?: return
        val draft = state.autoDownloadRule
        if (draft.isSaving) return

        val rule = DownloadSyncRule(
            seriesId = series.id,
            playlistId = series.playlistId,
            seriesTitle = series.title,
            enabled = draft.enabled,
            keepUnwatchedCount = draft.keepUnwatchedCount.coerceIn(1, MAX_KEEP_UNWATCHED).toUInt(),
            deleteWatched = draft.deleteWatched,
            wifiOnly = draft.wifiOnly,
            updatedAt = clockNowSecs(),
        )

        _uiState.update {
            it.copy(
                autoDownloadRule = it.autoDownloadRule.copy(isSaving = true),
                errorBanner = null,
            )
        }

        viewModelScope.launch {
            try {
                repository.upsertDownloadSyncRule(rule)
                _uiState.update { current ->
                    current.copy(
                        autoDownloadRule = current.autoDownloadRule.copy(
                            isSaving = false,
                            isSheetOpen = false,
                        ),
                        statusMessage = if (rule.enabled) {
                            "Auto-download enabled (keep ${rule.keepUnwatchedCount} unwatched)"
                        } else {
                            "Auto-download rule saved (disabled)"
                        },
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _uiState.update { current ->
                    current.copy(
                        autoDownloadRule = current.autoDownloadRule.copy(isSaving = false),
                        errorBanner = ErrorSanitizer.toUserMessage(t),
                    )
                }
            }
        }
    }

    companion object {
        const val MAX_KEEP_UNWATCHED = 20

        fun projectMovieDetail(movie: VodMovie): VodMovieDetailUi {
            val effectiveMs = VodProgressMath.effectiveDurationMs(movie.durationMs, movie.durationSecs)
            return VodMovieDetailUi(
                movie = movie,
                resumeProgress = VodProgressMath.resumeFraction(
                    resumePositionMs = movie.resumePositionMs,
                    durationMs = movie.durationMs,
                    durationSecs = movie.durationSecs,
                ),
                hasResume = VodProgressMath.hasActiveResume(movie.resumePositionMs, movie.isWatched),
                isWatched = movie.isWatched,
                isDownloaded = movie.isDownloaded,
                isFavorite = movie.isFavorite,
                durationLabel = VodProgressMath.formatDurationMs(effectiveMs),
                remainingLabel = if (VodProgressMath.hasActiveResume(movie.resumePositionMs, movie.isWatched)) {
                    VodProgressMath.formatRemainingLabel(
                        resumePositionMs = movie.resumePositionMs,
                        durationMs = movie.durationMs,
                        durationSecs = movie.durationSecs,
                    )
                } else {
                    null
                },
            )
        }

        fun projectEpisode(episode: VodEpisode): VodEpisodeUiItem {
            val effectiveMs = VodProgressMath.effectiveDurationMs(episode.durationMs, episode.durationSecs)
            val hasResume = VodProgressMath.hasActiveResume(episode.resumePositionMs, episode.isWatched)
            return VodEpisodeUiItem(
                episode = episode,
                resumeProgress = VodProgressMath.resumeFraction(
                    resumePositionMs = episode.resumePositionMs,
                    durationMs = episode.durationMs,
                    durationSecs = episode.durationSecs,
                ),
                hasResume = hasResume,
                isWatched = episode.isWatched,
                isDownloaded = episode.isDownloaded,
                durationLabel = VodProgressMath.formatDurationMs(effectiveMs),
                remainingLabel = if (hasResume) {
                    VodProgressMath.formatRemainingLabel(
                        resumePositionMs = episode.resumePositionMs,
                        durationMs = episode.durationMs,
                        durationSecs = episode.durationSecs,
                    )
                } else {
                    null
                },
            )
        }

        fun projectEpisodesForSeason(
            episodes: List<VodEpisode>,
            seasonNumber: Int?,
        ): List<VodEpisodeUiItem> {
            val filtered = if (seasonNumber == null) {
                episodes
            } else {
                episodes.filter { it.seasonNumber == seasonNumber }
            }
            return filtered
                .sortedWith(compareBy<VodEpisode> { it.seasonNumber }.thenBy { it.episodeNumber })
                .map(::projectEpisode)
        }

        private fun pickInitialSeason(
            episodes: List<VodEpisode>,
            seasons: List<Int>,
        ): Int? {
            if (seasons.isEmpty()) return null
            val inProgress = episodes.firstOrNull {
                VodProgressMath.hasActiveResume(it.resumePositionMs, it.isWatched)
            }
            if (inProgress != null) return inProgress.seasonNumber
            val firstUnwatched = episodes.firstOrNull { !it.isWatched }
            if (firstUnwatched != null) return firstUnwatched.seasonNumber
            return seasons.first()
        }

        fun pickNextPlayableEpisode(episodes: List<VodEpisode>): VodEpisodeUiItem? {
            if (episodes.isEmpty()) return null
            val inProgress = episodes.firstOrNull {
                VodProgressMath.hasActiveResume(it.resumePositionMs, it.isWatched)
            }
            val candidate = inProgress ?: episodes.firstOrNull { !it.isWatched } ?: episodes.first()
            return projectEpisode(candidate)
        }
    }
}
