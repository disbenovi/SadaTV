package app.navi.sadatv.feature.live

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.navi.sadatv.core.ErrorSanitizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.tivi_core.CategoryItem
import uniffi.tivi_core.ChannelNowNext
import uniffi.tivi_core.CustomGroup
import uniffi.tivi_core.EpgChannelWindow
import uniffi.tivi_core.EpgProgram
import uniffi.tivi_core.LiveChannel
import uniffi.tivi_core.PlaylistSummary
import uniffi.tivi_core.StreamKind
import uniffi.tivi_core.TiviEngineInterface
import uniffi.tivi_core.VirtualChannel
import uniffi.tivi_core.VirtualChannelItemInput
import uniffi.tivi_core.VirtualNowPlaying
import uniffi.tivi_core.VodMovie
import uniffi.tivi_core.VodSortOrder

interface LiveRepository {
    suspend fun listPlaylists(): List<PlaylistSummary>
    suspend fun listCategories(playlistId: String?, includeHidden: Boolean): List<CategoryItem>
    suspend fun listCustomGroups(includeHidden: Boolean): List<CustomGroup>
    suspend fun queryLiveChannels(
        playlistId: String?,
        categoryId: String?,
        customGroupId: String?,
        includeHidden: Boolean,
        query: String?,
        limit: UInt,
        offset: UInt,
    ): List<LiveChannel>

    suspend fun listFavoriteChannels(includeHidden: Boolean): List<LiveChannel>
    suspend fun getNowNext(channelIds: List<String>, nowTs: Long): List<ChannelNowNext>
    suspend fun queryEpgWindow(
        channelIds: List<String>,
        startTs: Long,
        endTs: Long,
    ): List<EpgChannelWindow>

    suspend fun setFavorite(playlistId: String, streamId: String, isFavorite: Boolean)
    suspend fun listVirtualChannels(): List<VirtualChannel>
    suspend fun createVirtualChannel(
        name: String,
        logoUrl: String?,
        epochStartTs: Long,
        items: List<VirtualChannelItemInput>,
    ): VirtualChannel

    suspend fun deleteVirtualChannel(virtualChannelId: String)
    suspend fun resolveVirtualChannelNow(virtualChannelId: String, nowTs: Long): VirtualNowPlaying
    suspend fun queryVodMovies(
        playlistId: String?,
        includeHidden: Boolean,
        limit: UInt,
        offset: UInt,
    ): List<VodMovie>
}

class RustLiveRepository(
    private val engine: TiviEngineInterface,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : LiveRepository {
    override suspend fun listPlaylists(): List<PlaylistSummary> =
        withContext(ioDispatcher) { engine.listPlaylists() }

    override suspend fun listCategories(playlistId: String?, includeHidden: Boolean): List<CategoryItem> =
        withContext(ioDispatcher) {
            engine.listCategories(playlistId, StreamKind.LIVE, includeHidden)
        }

    override suspend fun listCustomGroups(includeHidden: Boolean): List<CustomGroup> =
        withContext(ioDispatcher) { engine.listCustomGroups(includeHidden) }

    override suspend fun queryLiveChannels(
        playlistId: String?,
        categoryId: String?,
        customGroupId: String?,
        includeHidden: Boolean,
        query: String?,
        limit: UInt,
        offset: UInt,
    ): List<LiveChannel> = withContext(ioDispatcher) {
        engine.queryLiveChannels(
            playlistId = playlistId,
            categoryId = categoryId,
            customGroupId = customGroupId,
            includeHidden = includeHidden,
            query = query,
            limit = limit,
            offset = offset,
        )
    }

    override suspend fun listFavoriteChannels(includeHidden: Boolean): List<LiveChannel> =
        withContext(ioDispatcher) { engine.listFavoriteChannels(includeHidden) }

    override suspend fun getNowNext(channelIds: List<String>, nowTs: Long): List<ChannelNowNext> =
        withContext(ioDispatcher) { engine.getNowNext(channelIds, nowTs) }

    override suspend fun queryEpgWindow(
        channelIds: List<String>,
        startTs: Long,
        endTs: Long,
    ): List<EpgChannelWindow> = withContext(ioDispatcher) {
        engine.queryEpgWindow(channelIds, startTs, endTs)
    }

    override suspend fun setFavorite(playlistId: String, streamId: String, isFavorite: Boolean) {
        withContext(ioDispatcher) {
            engine.setFavorite(playlistId, streamId, StreamKind.LIVE, isFavorite)
        }
    }

    override suspend fun listVirtualChannels(): List<VirtualChannel> =
        withContext(ioDispatcher) { engine.listVirtualChannels() }

    override suspend fun createVirtualChannel(
        name: String,
        logoUrl: String?,
        epochStartTs: Long,
        items: List<VirtualChannelItemInput>,
    ): VirtualChannel = withContext(ioDispatcher) {
        engine.createVirtualChannel(name, logoUrl, epochStartTs, items)
    }

    override suspend fun deleteVirtualChannel(virtualChannelId: String) {
        withContext(ioDispatcher) { engine.deleteVirtualChannel(virtualChannelId) }
    }

    override suspend fun resolveVirtualChannelNow(
        virtualChannelId: String,
        nowTs: Long,
    ): VirtualNowPlaying = withContext(ioDispatcher) {
        engine.resolveVirtualChannelNow(virtualChannelId, nowTs)
    }

    override suspend fun queryVodMovies(
        playlistId: String?,
        includeHidden: Boolean,
        limit: UInt,
        offset: UInt,
    ): List<VodMovie> = withContext(ioDispatcher) {
        engine.queryVodMovies(
            playlistId = playlistId,
            categoryId = null,
            includeHidden = includeHidden,
            sort = VodSortOrder.ADDED_DESC,
            limit = limit,
            offset = offset,
        )
    }
}

object EpgViewportMath {
    const val HALF_HOUR_SECS = 1_800L
    const val DEFAULT_LOOKBACK_SECS = 2L * 3_600L
    const val DEFAULT_WINDOW_SPAN_SECS = 8L * 3_600L
    const val DEFAULT_SHIFT_SECS = 3L * 3_600L

    fun defaultWindow(nowTs: Long): Pair<Long, Long> {
        val rawStart = (nowTs - DEFAULT_LOOKBACK_SECS).coerceAtLeast(0L)
        val alignedStart = (rawStart / HALF_HOUR_SECS) * HALF_HOUR_SECS
        return alignedStart to (alignedStart + DEFAULT_WINDOW_SPAN_SECS)
    }

    fun shiftWindow(startTs: Long, endTs: Long, deltaSecs: Long): Pair<Long, Long> {
        val span = (endTs - startTs).coerceAtLeast(HALF_HOUR_SECS)
        val nextStart = (startTs + deltaSecs).coerceAtLeast(0L)
        return nextStart to (nextStart + span)
    }

    fun visibleBatchToFetch(
        channels: List<LiveChannel>,
        firstVisibleIndex: Int,
        lastVisibleIndex: Int,
        alreadyLoadedChannelIds: Set<String>,
        bufferRows: Int = 8,
        maxBatchSize: Int = 30,
    ): List<String> {
        if (channels.isEmpty() || lastVisibleIndex < firstVisibleIndex) return emptyList()
        val from = (firstVisibleIndex - bufferRows).coerceIn(0, channels.lastIndex)
        val to = (lastVisibleIndex + bufferRows).coerceIn(from, channels.lastIndex)
        val ids = ArrayList<String>(minOf(maxBatchSize, to - from + 1))
        for (idx in from..to) {
            val id = channels[idx].id
            if (id !in alreadyLoadedChannelIds) {
                ids.add(id)
                if (ids.size >= maxBatchSize) break
            }
        }
        return ids
    }

    fun programProgress(programStartTs: Long, programEndTs: Long, nowTs: Long): Float {
        val duration = (programEndTs - programStartTs).coerceAtLeast(1L)
        if (nowTs <= programStartTs) return 0f
        if (nowTs >= programEndTs) return 1f
        return ((nowTs - programStartTs).toFloat() / duration.toFloat()).coerceIn(0f, 1f)
    }

    fun isCatchupEligible(channel: LiveChannel, program: EpgProgram, nowTs: Long): Boolean {
        if (program.endTs > nowTs) return false
        return program.hasCatchup || channel.catchupMode != uniffi.tivi_core.CatchupMode.NONE
    }
}

sealed interface LiveFilter {
    data object All : LiveFilter
    data object Favorites : LiveFilter
    data class Category(val categoryId: String, val name: String) : LiveFilter
    data class CustomGroup(val groupId: String, val name: String) : LiveFilter
    data object VirtualChannels : LiveFilter
}

enum class LiveViewMode {
    LIST,
    EPG_GUIDE,
}

data class LiveUiState(
    val playlists: List<PlaylistSummary> = emptyList(),
    val selectedPlaylistId: String? = null,
    val categories: List<CategoryItem> = emptyList(),
    val customGroups: List<CustomGroup> = emptyList(),
    val selectedFilter: LiveFilter = LiveFilter.All,
    val viewMode: LiveViewMode = LiveViewMode.LIST,
    val searchQuery: String = "",
    val channels: List<LiveChannel> = emptyList(),
    val isLoading: Boolean = false,
    val isLoadingMore: Boolean = false,
    val hasMoreChannels: Boolean = false,
    val nowNextByChannelId: Map<String, ChannelNowNext> = emptyMap(),
    val epgWindowStartTs: Long = 0L,
    val epgWindowEndTs: Long = 0L,
    val epgNowTs: Long = 0L,
    val epgProgramsByChannelId: Map<String, List<EpgProgram>> = emptyMap(),
    val epgLoadedChannelIds: Set<String> = emptySet(),
    val virtualChannels: List<VirtualChannel> = emptyList(),
    val virtualNowPlaying: Map<String, VirtualNowPlaying> = emptyMap(),
    val isVirtualSheetOpen: Boolean = false,
    val isCreatingVirtualChannel: Boolean = false,
    val candidateMovies: List<VodMovie> = emptyList(),
    val errorBanner: String? = null,
)

sealed interface LiveAction {
    data object Refresh : LiveAction
    data class SelectPlaylist(val playlistId: String?) : LiveAction
    data class SelectFilter(val filter: LiveFilter) : LiveAction
    data class SetViewMode(val mode: LiveViewMode) : LiveAction
    data class UpdateSearchQuery(val query: String) : LiveAction
    data object LoadMoreChannels : LiveAction
    data class EpgVisibleRangeChanged(val firstVisible: Int, val lastVisible: Int) : LiveAction
    data class ShiftEpgWindow(val deltaSecs: Long) : LiveAction
    data object JumpEpgToNow : LiveAction
    data class ToggleFavorite(val channel: LiveChannel) : LiveAction
    data class PlayChannel(val channel: LiveChannel) : LiveAction
    data class PlayCatchup(val channel: LiveChannel, val program: EpgProgram) : LiveAction
    data class AddToMultiView(val channel: LiveChannel) : LiveAction
    data class RequestDvrRecord(val channel: LiveChannel, val program: EpgProgram? = null) : LiveAction
    data object OpenVirtualChannelSheet : LiveAction
    data object CloseVirtualChannelSheet : LiveAction
    data class CreateVirtualChannel(
        val name: String,
        val items: List<VirtualChannelItemInput>,
    ) : LiveAction

    data class DeleteVirtualChannel(val virtualChannelId: String) : LiveAction
    data class PlayVirtualChannel(val virtualChannel: VirtualChannel) : LiveAction
    data object DismissError : LiveAction
}

sealed interface LiveEffect {
    data class LaunchChannel(val channels: List<LiveChannel>, val startIndex: Int) : LiveEffect
    data class LaunchCatchup(val channel: LiveChannel, val program: EpgProgram) : LiveEffect
    data class LaunchVirtualChannel(val virtualChannel: VirtualChannel) : LiveEffect
    data class LaunchMultiView(val channel: LiveChannel) : LiveEffect
    data class TriggerDvrRecord(val channel: LiveChannel, val program: EpgProgram?) : LiveEffect
}

class LiveViewModel(
    private val repository: LiveRepository,
    private val clockNowSecs: () -> Long = { System.currentTimeMillis() / 1_000L },
    private val includeHidden: Boolean = false,
    private val searchDebounceMs: Long = 150L,
) : ViewModel() {

    private val initialNow = clockNowSecs()
    private val initialWindow = EpgViewportMath.defaultWindow(initialNow)

    private val _uiState = MutableStateFlow(
        LiveUiState(
            epgWindowStartTs = initialWindow.first,
            epgWindowEndTs = initialWindow.second,
            epgNowTs = initialNow,
        ),
    )
    val uiState: StateFlow<LiveUiState> = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<LiveEffect>(extraBufferCapacity = 8)
    val effects: SharedFlow<LiveEffect> = _effects.asSharedFlow()

    private var loadChannelsJob: Job? = null
    private var searchJob: Job? = null
    private var epgFetchJob: Job? = null

    init {
        loadInitialData()
    }

    fun onAction(action: LiveAction) {
        when (action) {
            is LiveAction.Refresh -> loadInitialData()
            is LiveAction.SelectPlaylist -> {
                _uiState.update {
                    it.copy(
                        selectedPlaylistId = action.playlistId,
                        selectedFilter = if (it.selectedFilter is LiveFilter.Category) LiveFilter.All else it.selectedFilter,
                    )
                }
                reloadCategoriesAndChannels()
            }
            is LiveAction.SelectFilter -> {
                _uiState.update { it.copy(selectedFilter = action.filter) }
                if (action.filter is LiveFilter.VirtualChannels) {
                    refreshVirtualChannels()
                } else {
                    loadFirstChannelPage()
                }
            }
            is LiveAction.SetViewMode -> {
                _uiState.update {
                    val nextFilter = if (action.mode == LiveViewMode.EPG_GUIDE && it.selectedFilter is LiveFilter.VirtualChannels) {
                        LiveFilter.All
                    } else {
                        it.selectedFilter
                    }
                    it.copy(viewMode = action.mode, selectedFilter = nextFilter)
                }
                if (action.mode == LiveViewMode.EPG_GUIDE) {
                    val count = _uiState.value.channels.size
                    if (count > 0) {
                        fetchEpgForRange(0, minOf(count - 1, 15))
                    }
                }
            }
            is LiveAction.UpdateSearchQuery -> {
                _uiState.update { it.copy(searchQuery = action.query) }
                searchJob?.cancel()
                searchJob = viewModelScope.launch {
                    if (searchDebounceMs > 0L) delay(searchDebounceMs)
                    loadFirstChannelPage()
                }
            }
            is LiveAction.LoadMoreChannels -> loadNextChannelPage()
            is LiveAction.EpgVisibleRangeChanged -> {
                fetchEpgForRange(action.firstVisible, action.lastVisible)
            }
            is LiveAction.ShiftEpgWindow -> {
                val now = clockNowSecs()
                val (nextStart, nextEnd) = EpgViewportMath.shiftWindow(
                    _uiState.value.epgWindowStartTs,
                    _uiState.value.epgWindowEndTs,
                    action.deltaSecs,
                )
                _uiState.update {
                    it.copy(
                        epgWindowStartTs = nextStart,
                        epgWindowEndTs = nextEnd,
                        epgNowTs = now,
                        epgProgramsByChannelId = emptyMap(),
                        epgLoadedChannelIds = emptySet(),
                    )
                }
                val count = _uiState.value.channels.size
                if (count > 0) fetchEpgForRange(0, minOf(count - 1, 15))
            }
            is LiveAction.JumpEpgToNow -> {
                val now = clockNowSecs()
                val (nextStart, nextEnd) = EpgViewportMath.defaultWindow(now)
                _uiState.update {
                    it.copy(
                        epgWindowStartTs = nextStart,
                        epgWindowEndTs = nextEnd,
                        epgNowTs = now,
                        epgProgramsByChannelId = emptyMap(),
                        epgLoadedChannelIds = emptySet(),
                    )
                }
                val count = _uiState.value.channels.size
                if (count > 0) fetchEpgForRange(0, minOf(count - 1, 15))
            }
            is LiveAction.ToggleFavorite -> toggleFavorite(action.channel)
            is LiveAction.PlayChannel -> {
                val list = _uiState.value.channels
                val idx = list.indexOfFirst { it.id == action.channel.id }
                if (idx >= 0) {
                    _effects.tryEmit(LiveEffect.LaunchChannel(list, idx))
                } else {
                    _effects.tryEmit(LiveEffect.LaunchChannel(listOf(action.channel), 0))
                }
            }
            is LiveAction.PlayCatchup -> {
                _effects.tryEmit(LiveEffect.LaunchCatchup(action.channel, action.program))
            }
            is LiveAction.AddToMultiView -> {
                _effects.tryEmit(LiveEffect.LaunchMultiView(action.channel))
            }
            is LiveAction.RequestDvrRecord -> {
                _effects.tryEmit(LiveEffect.TriggerDvrRecord(action.channel, action.program))
            }
            is LiveAction.OpenVirtualChannelSheet -> openVirtualSheet()
            is LiveAction.CloseVirtualChannelSheet -> {
                _uiState.update { it.copy(isVirtualSheetOpen = false) }
            }
            is LiveAction.CreateVirtualChannel -> createVirtualChannel(action.name, action.items)
            is LiveAction.DeleteVirtualChannel -> deleteVirtualChannel(action.virtualChannelId)
            is LiveAction.PlayVirtualChannel -> {
                _effects.tryEmit(LiveEffect.LaunchVirtualChannel(action.virtualChannel))
            }
            is LiveAction.DismissError -> _uiState.update { it.copy(errorBanner = null) }
        }
    }

    private fun loadInitialData() {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, errorBanner = null) }
            try {
                val playlists = repository.listPlaylists()
                val categories = repository.listCategories(_uiState.value.selectedPlaylistId, includeHidden)
                val customGroups = repository.listCustomGroups(includeHidden)
                val virtualChannels = repository.listVirtualChannels()
                _uiState.update {
                    it.copy(
                        playlists = playlists,
                        categories = categories,
                        customGroups = customGroups,
                        virtualChannels = virtualChannels,
                    )
                }
                loadFirstChannelPage()
                refreshVirtualNowPlaying(virtualChannels)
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

    private fun reloadCategoriesAndChannels() {
        viewModelScope.launch {
            runCatching {
                repository.listCategories(_uiState.value.selectedPlaylistId, includeHidden)
            }.onSuccess { cats ->
                _uiState.update { it.copy(categories = cats) }
            }
            loadFirstChannelPage()
        }
    }

    private fun loadFirstChannelPage() {
        loadChannelsJob?.cancel()
        loadChannelsJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isLoading = true,
                    isLoadingMore = false,
                    errorBanner = null,
                    epgProgramsByChannelId = emptyMap(),
                    epgLoadedChannelIds = emptySet(),
                )
            }
            try {
                val state = _uiState.value
                val (channels, hasMore) = fetchChannelsPage(state, offset = 0u)
                val nowTs = clockNowSecs()
                val nowNextMap = fetchNowNextBatch(channels.take(NOW_NEXT_BATCH_SIZE), nowTs)

                _uiState.update {
                    it.copy(
                        channels = channels,
                        hasMoreChannels = hasMore,
                        nowNextByChannelId = nowNextMap,
                        epgNowTs = nowTs,
                        isLoading = false,
                    )
                }

                if (_uiState.value.viewMode == LiveViewMode.EPG_GUIDE && channels.isNotEmpty()) {
                    fetchEpgForRange(0, minOf(channels.lastIndex, 15))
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

    private fun loadNextChannelPage() {
        val state = _uiState.value
        if (state.isLoading || state.isLoadingMore || !state.hasMoreChannels) return
        if (state.selectedFilter is LiveFilter.Favorites) return

        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingMore = true) }
            try {
                val offset = state.channels.size.toUInt()
                val (nextBatch, hasMore) = fetchChannelsPage(state, offset = offset)
                val nowTs = clockNowSecs()
                val nowNextMap = fetchNowNextBatch(nextBatch.take(NOW_NEXT_BATCH_SIZE), nowTs)
                _uiState.update { current ->
                    current.copy(
                        channels = current.channels + nextBatch,
                        hasMoreChannels = hasMore,
                        nowNextByChannelId = current.nowNextByChannelId + nowNextMap,
                        isLoadingMore = false,
                    )
                }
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

    private suspend fun fetchChannelsPage(
        state: LiveUiState,
        offset: UInt,
    ): Pair<List<LiveChannel>, Boolean> {
        val query = state.searchQuery.trim().takeIf { it.isNotEmpty() }
        return when (val filter = state.selectedFilter) {
            is LiveFilter.Favorites -> {
                val favs = repository.listFavoriteChannels(includeHidden)
                val filtered = favs.filter { ch ->
                    (state.selectedPlaylistId == null || ch.playlistId == state.selectedPlaylistId) &&
                        (query == null || ch.name.contains(query, ignoreCase = true))
                }
                filtered to false
            }
            is LiveFilter.Category -> {
                val rows = repository.queryLiveChannels(
                    playlistId = state.selectedPlaylistId,
                    categoryId = filter.categoryId,
                    customGroupId = null,
                    includeHidden = includeHidden,
                    query = query,
                    limit = PAGE_SIZE,
                    offset = offset,
                )
                rows to (rows.size.toUInt() >= PAGE_SIZE)
            }
            is LiveFilter.CustomGroup -> {
                val rows = repository.queryLiveChannels(
                    playlistId = state.selectedPlaylistId,
                    categoryId = null,
                    customGroupId = filter.groupId,
                    includeHidden = includeHidden,
                    query = query,
                    limit = PAGE_SIZE,
                    offset = offset,
                )
                rows to (rows.size.toUInt() >= PAGE_SIZE)
            }
            is LiveFilter.All, is LiveFilter.VirtualChannels -> {
                val rows = repository.queryLiveChannels(
                    playlistId = state.selectedPlaylistId,
                    categoryId = null,
                    customGroupId = null,
                    includeHidden = includeHidden,
                    query = query,
                    limit = PAGE_SIZE,
                    offset = offset,
                )
                rows to (rows.size.toUInt() >= PAGE_SIZE)
            }
        }
    }

    private suspend fun fetchNowNextBatch(
        channels: List<LiveChannel>,
        nowTs: Long,
    ): Map<String, ChannelNowNext> {
        if (channels.isEmpty()) return emptyMap()
        return runCatching {
            repository.getNowNext(channels.map { it.id }, nowTs)
                .associateBy { it.channelId }
        }.getOrDefault(emptyMap())
    }

    private fun fetchEpgForRange(firstVisible: Int, lastVisible: Int) {
        val state = _uiState.value
        val batchIds = EpgViewportMath.visibleBatchToFetch(
            channels = state.channels,
            firstVisibleIndex = firstVisible,
            lastVisibleIndex = lastVisible,
            alreadyLoadedChannelIds = state.epgLoadedChannelIds,
        )
        if (batchIds.isEmpty()) return

        epgFetchJob?.cancel()
        epgFetchJob = viewModelScope.launch {
            try {
                val current = _uiState.value
                val windows = repository.queryEpgWindow(
                    channelIds = batchIds,
                    startTs = current.epgWindowStartTs,
                    endTs = current.epgWindowEndTs,
                )
                val addedPrograms = windows.associate { it.channel.id to it.programs }
                val nowNextUpdates = mutableMapOf<String, ChannelNowNext>()
                val nowTs = clockNowSecs()
                windows.forEach { win ->
                    val nowProg = win.programs.firstOrNull { it.startTs <= nowTs && it.endTs > nowTs }
                    val nextProg = win.programs.firstOrNull { it.startTs > nowTs }
                    nowNextUpdates[win.channel.id] = ChannelNowNext(
                        channelId = win.channel.id,
                        now = nowProg,
                        next = nextProg,
                    )
                }
                _uiState.update { latest ->
                    latest.copy(
                        epgNowTs = nowTs,
                        epgProgramsByChannelId = latest.epgProgramsByChannelId + addedPrograms,
                        epgLoadedChannelIds = latest.epgLoadedChannelIds + batchIds,
                        nowNextByChannelId = latest.nowNextByChannelId + nowNextUpdates,
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _uiState.update { it.copy(errorBanner = ErrorSanitizer.toUserMessage(t)) }
            }
        }
    }

    private fun toggleFavorite(channel: LiveChannel) {
        val targetFav = !channel.isFavorite
        _uiState.update { state ->
            val updated = state.channels.mapNotNull { item ->
                if (item.id != channel.id) {
                    item
                } else if (state.selectedFilter is LiveFilter.Favorites && !targetFav) {
                    null
                } else {
                    item.copy(isFavorite = targetFav)
                }
            }
            state.copy(channels = updated)
        }

        viewModelScope.launch {
            try {
                repository.setFavorite(channel.playlistId, channel.id, targetFav)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _uiState.update { state ->
                    val reverted = state.channels.map { item ->
                        if (item.id == channel.id) item.copy(isFavorite = channel.isFavorite) else item
                    }
                    state.copy(
                        channels = reverted,
                        errorBanner = ErrorSanitizer.toUserMessage(t),
                    )
                }
            }
        }
    }

    private fun openVirtualSheet() {
        _uiState.update { it.copy(isVirtualSheetOpen = true) }
        refreshVirtualChannels()
        viewModelScope.launch {
            runCatching {
                repository.queryVodMovies(
                    playlistId = _uiState.value.selectedPlaylistId,
                    includeHidden = includeHidden,
                    limit = 50u,
                    offset = 0u,
                )
            }.onSuccess { movies ->
                _uiState.update { it.copy(candidateMovies = movies) }
            }
        }
    }

    private fun refreshVirtualChannels() {
        viewModelScope.launch {
            try {
                val list = repository.listVirtualChannels()
                _uiState.update { it.copy(virtualChannels = list) }
                refreshVirtualNowPlaying(list)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _uiState.update { it.copy(errorBanner = ErrorSanitizer.toUserMessage(t)) }
            }
        }
    }

    private suspend fun refreshVirtualNowPlaying(channels: List<VirtualChannel>) {
        if (channels.isEmpty()) {
            _uiState.update { it.copy(virtualNowPlaying = emptyMap()) }
            return
        }
        val nowTs = clockNowSecs()
        val resolved = buildMap {
            channels.forEach { vc ->
                runCatching { repository.resolveVirtualChannelNow(vc.id, nowTs) }
                    .onSuccess { put(vc.id, it) }
            }
        }
        _uiState.update { it.copy(virtualNowPlaying = resolved) }
    }

    private fun createVirtualChannel(
        name: String,
        items: List<VirtualChannelItemInput>,
    ) {
        if (name.isBlank() || items.isEmpty()) {
            _uiState.update {
                it.copy(errorBanner = "Enter a channel name and pick at least one item.")
            }
            return
        }
        _uiState.update { it.copy(isCreatingVirtualChannel = true, errorBanner = null) }
        viewModelScope.launch {
            try {
                val nowTs = clockNowSecs()
                repository.createVirtualChannel(
                    name = name.trim(),
                    logoUrl = null,
                    epochStartTs = nowTs,
                    items = items,
                )
                val updated = repository.listVirtualChannels()
                _uiState.update {
                    it.copy(
                        isCreatingVirtualChannel = false,
                        virtualChannels = updated,
                    )
                }
                refreshVirtualNowPlaying(updated)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isCreatingVirtualChannel = false,
                        errorBanner = ErrorSanitizer.toUserMessage(t),
                    )
                }
            }
        }
    }

    private fun deleteVirtualChannel(virtualChannelId: String) {
        viewModelScope.launch {
            try {
                repository.deleteVirtualChannel(virtualChannelId)
                val updated = repository.listVirtualChannels()
                _uiState.update {
                    it.copy(
                        virtualChannels = updated,
                        virtualNowPlaying = it.virtualNowPlaying - virtualChannelId,
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _uiState.update { it.copy(errorBanner = ErrorSanitizer.toUserMessage(t)) }
            }
        }
    }

    companion object {
        const val PAGE_SIZE: UInt = 100u
        const val NOW_NEXT_BATCH_SIZE = 40
    }
}
