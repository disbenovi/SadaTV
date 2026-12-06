package app.navi.sadatv.feature.vod

import app.navi.sadatv.feature.onboarding.MainDispatcherRule
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import uniffi.tivi_core.CategoryItem
import uniffi.tivi_core.DownloadSyncRule
import uniffi.tivi_core.PlaylistKind
import uniffi.tivi_core.PlaylistSummary
import uniffi.tivi_core.StreamKind
import uniffi.tivi_core.TiviException
import uniffi.tivi_core.VodEpisode
import uniffi.tivi_core.VodMovie
import uniffi.tivi_core.VodSeries
import uniffi.tivi_core.VodSeriesDetail
import uniffi.tivi_core.VodSortOrder

private data class VodQueryCall(
    val playlistId: String?,
    val categoryId: String?,
    val sort: VodSortOrder,
    val limit: UInt,
    val offset: UInt,
)

private class FakeVodRepository : VodRepository {
    val playlists = mutableListOf<PlaylistSummary>()
    val categories = mutableListOf<CategoryItem>()
    val movies = mutableListOf<VodMovie>()
    val seriesList = mutableListOf<VodSeries>()
    val movieDetails = mutableMapOf<String, VodMovie>()
    val seriesDetails = mutableMapOf<String, VodSeriesDetail>()
    val savedSyncRules = mutableListOf<DownloadSyncRule>()

    val movieQueryCalls = mutableListOf<VodQueryCall>()
    val seriesQueryCalls = mutableListOf<VodQueryCall>()
    val detailMovieFetchCalls = mutableListOf<Pair<String, Boolean>>()
    val detailSeriesFetchCalls = mutableListOf<Pair<String, Boolean>>()
    val favoriteCalls = mutableListOf<Triple<String, StreamKind, Boolean>>()

    var remoteDetailError: Throwable? = null
    var cachedDetailError: Throwable? = null
    var setFavoriteError: Throwable? = null
    var upsertRuleError: Throwable? = null

    override suspend fun listPlaylists(): List<PlaylistSummary> = playlists.toList()

    override suspend fun listCategories(
        playlistId: String?,
        kind: StreamKind,
        includeHidden: Boolean,
    ): List<CategoryItem> = categories.filter { cat ->
        cat.kind == kind && (playlistId == null || cat.playlistId == playlistId)
    }

    override suspend fun queryVodMovies(
        playlistId: String?,
        categoryId: String?,
        includeHidden: Boolean,
        sort: VodSortOrder,
        limit: UInt,
        offset: UInt,
    ): List<VodMovie> {
        movieQueryCalls += VodQueryCall(playlistId, categoryId, sort, limit, offset)
        val filtered = movies.filter { m ->
            (playlistId == null || m.playlistId == playlistId) &&
                (categoryId == null || m.categoryId == categoryId)
        }
        val sorted = when (sort) {
            VodSortOrder.DEFAULT -> filtered
            VodSortOrder.TITLE_ASC -> filtered.sortedBy { it.title }
            VodSortOrder.TITLE_DESC -> filtered.sortedByDescending { it.title }
            VodSortOrder.ADDED_DESC -> filtered.sortedByDescending { it.addedAt ?: 0L }
            VodSortOrder.RATING_DESC -> filtered.sortedByDescending { it.rating ?: 0.0 }
            VodSortOrder.YEAR_DESC -> filtered.sortedByDescending { it.year ?: 0 }
        }
        return sorted.drop(offset.toInt()).take(limit.toInt())
    }

    override suspend fun queryVodSeries(
        playlistId: String?,
        categoryId: String?,
        includeHidden: Boolean,
        sort: VodSortOrder,
        limit: UInt,
        offset: UInt,
    ): List<VodSeries> {
        seriesQueryCalls += VodQueryCall(playlistId, categoryId, sort, limit, offset)
        val filtered = seriesList.filter { s ->
            (playlistId == null || s.playlistId == playlistId) &&
                (categoryId == null || s.categoryId == categoryId)
        }
        val sorted = when (sort) {
            VodSortOrder.DEFAULT -> filtered
            VodSortOrder.TITLE_ASC -> filtered.sortedBy { it.title }
            VodSortOrder.TITLE_DESC -> filtered.sortedByDescending { it.title }
            VodSortOrder.ADDED_DESC -> filtered.sortedByDescending { it.addedAt ?: 0L }
            VodSortOrder.RATING_DESC -> filtered.sortedByDescending { it.rating ?: 0.0 }
            VodSortOrder.YEAR_DESC -> filtered.sortedByDescending { it.year ?: 0 }
        }
        return sorted.drop(offset.toInt()).take(limit.toInt())
    }

    override suspend fun getVodMovieDetail(movieId: String, fetchRemote: Boolean): VodMovie {
        detailMovieFetchCalls += movieId to fetchRemote
        if (fetchRemote) {
            remoteDetailError?.let { throw it }
        } else {
            cachedDetailError?.let { throw it }
        }
        return movieDetails[movieId] ?: throw TiviException.NotFound()
    }

    override suspend fun getVodSeriesDetail(seriesId: String, fetchRemote: Boolean): VodSeriesDetail {
        detailSeriesFetchCalls += seriesId to fetchRemote
        if (fetchRemote) {
            remoteDetailError?.let { throw it }
        } else {
            cachedDetailError?.let { throw it }
        }
        return seriesDetails[seriesId] ?: throw TiviException.NotFound()
    }

    override suspend fun setFavorite(
        playlistId: String,
        streamId: String,
        kind: StreamKind,
        isFavorite: Boolean,
    ) {
        setFavoriteError?.let { throw it }
        favoriteCalls += Triple(streamId, kind, isFavorite)
        movieDetails[streamId]?.let { m ->
            movieDetails[streamId] = m.copy(isFavorite = isFavorite)
        }
        seriesDetails[streamId]?.let { d ->
            seriesDetails[streamId] = d.copy(series = d.series.copy(isFavorite = isFavorite))
        }
    }

    override suspend fun upsertDownloadSyncRule(rule: DownloadSyncRule) {
        upsertRuleError?.let { throw it }
        savedSyncRules += rule
    }
}

private fun samplePlaylist(id: String, name: String): PlaylistSummary = PlaylistSummary(
    id = id,
    name = name,
    kind = PlaylistKind.XTREAM,
    serverHost = "https://example.invalid",
    hasCustomEpg = false,
    userAgent = null,
    epgOffsetMinutes = 0,
    allowCleartextHttp = false,
    liveCount = 10u,
    movieCount = 100u,
    seriesCount = 80u,
    lastRefreshedAt = 1_700_000_000L,
    lastEpgRefreshedAt = null,
    enabled = true,
)

private fun sampleMovie(
    id: String,
    title: String,
    playlistId: String = "pl-1",
    categoryId: String = "cat-action",
    year: Int? = 2024,
    rating: Double? = 8.1,
    resumeMs: Long = 0L,
    durationMs: Long = 7_200_000L,
    isWatched: Boolean = false,
    isDownloaded: Boolean = false,
    isFavorite: Boolean = false,
): VodMovie = VodMovie(
    id = id,
    playlistId = playlistId,
    providerStreamId = id,
    categoryId = categoryId,
    categoryName = "Action",
    title = title,
    posterUrl = "https://img.example.invalid/$id.jpg",
    backdropUrl = "https://img.example.invalid/${id}_bg.jpg",
    plot = "Plot for $title",
    cast = "Actor A, Actor B",
    genre = "Action, Sci-Fi",
    year = year,
    rating = rating,
    durationSecs = durationMs / 1_000L,
    containerExtension = "mp4",
    isFavorite = isFavorite,
    resumePositionMs = resumeMs,
    durationMs = durationMs,
    isWatched = isWatched,
    isDownloaded = isDownloaded,
    addedAt = 1_700_000_000L,
)

private fun sampleSeries(
    id: String,
    title: String,
    playlistId: String = "pl-1",
    categoryId: String = "cat-drama",
    year: Int? = 2023,
    rating: Double? = 8.7,
    isFavorite: Boolean = false,
): VodSeries = VodSeries(
    id = id,
    playlistId = playlistId,
    providerSeriesId = id,
    categoryId = categoryId,
    categoryName = "Drama",
    title = title,
    posterUrl = "https://img.example.invalid/$id.jpg",
    backdropUrl = "https://img.example.invalid/${id}_bg.jpg",
    plot = "Series plot for $title",
    cast = "Star One, Star Two",
    genre = "Drama",
    year = year,
    rating = rating,
    isFavorite = isFavorite,
    addedAt = 1_700_000_000L,
)

private fun sampleEpisode(
    id: String,
    seriesId: String,
    season: Int,
    episode: Int,
    title: String = "Episode $episode",
    resumeMs: Long = 0L,
    durationMs: Long = 3_600_000L,
    isWatched: Boolean = false,
    isDownloaded: Boolean = false,
): VodEpisode = VodEpisode(
    id = id,
    seriesId = seriesId,
    playlistId = "pl-1",
    providerEpisodeId = id,
    seasonNumber = season,
    episodeNumber = episode,
    title = title,
    plot = "Episode plot",
    stillUrl = "https://img.example.invalid/$id.jpg",
    durationSecs = durationMs / 1_000L,
    containerExtension = "mp4",
    resumePositionMs = resumeMs,
    durationMs = durationMs,
    isWatched = isWatched,
    isDownloaded = isDownloaded,
)

@OptIn(ExperimentalCoroutinesApi::class)
class VodViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun movieAndSeriesLazyPaginationFetchesPagesOf60AndStopsAtEnd() = runTest {
        val repo = FakeVodRepository().apply {
            playlists += samplePlaylist("pl-1", "Main")
            (1..95).forEach { idx ->
                movies += sampleMovie("mov-$idx", "Movie $idx")
            }
            (1..75).forEach { idx ->
                seriesList += sampleSeries("ser-$idx", "Series $idx")
            }
        }

        val vm = VodCatalogViewModel(repo, initialMode = VodCatalogMode.MOVIES)
        assertEquals(60, vm.uiState.value.movies.size)
        assertTrue(vm.uiState.value.hasMore)
        assertEquals(0u, repo.movieQueryCalls.first().offset)
        assertEquals(60u, repo.movieQueryCalls.first().limit)

        vm.onAction(VodCatalogAction.LoadMore)
        assertEquals(95, vm.uiState.value.movies.size)
        assertFalse(vm.uiState.value.hasMore)
        assertEquals(60u, repo.movieQueryCalls[1].offset)

        // Switching to SERIES mode loads series lazily from offset 0
        vm.onAction(VodCatalogAction.SetMode(VodCatalogMode.SERIES))
        assertEquals(VodCatalogMode.SERIES, vm.uiState.value.mode)
        assertEquals(60, vm.uiState.value.series.size)
        assertTrue(vm.uiState.value.hasMore)

        vm.onAction(VodCatalogAction.LoadMore)
        assertEquals(75, vm.uiState.value.series.size)
        assertFalse(vm.uiState.value.hasMore)
        assertEquals(60u, repo.seriesQueryCalls[1].offset)
    }

    @Test
    fun playlistCategoryAndSortFilteringReloadsCatalogCorrectly() = runTest {
        val repo = FakeVodRepository().apply {
            playlists += samplePlaylist("pl-1", "Alpha")
            playlists += samplePlaylist("pl-2", "Beta")
            categories += CategoryItem("cat-action", "pl-1", StreamKind.MOVIE, "Action", 2u, 1, false, false)
            categories += CategoryItem("cat-comedy", "pl-1", StreamKind.MOVIE, "Comedy", 1u, 2, false, false)
            categories += CategoryItem("cat-docs", "pl-2", StreamKind.MOVIE, "Docs", 1u, 1, false, false)

            movies += sampleMovie("m1", "Zebra Force", playlistId = "pl-1", categoryId = "cat-action", rating = 6.5)
            movies += sampleMovie("m2", "Apex Run", playlistId = "pl-1", categoryId = "cat-action", rating = 9.2)
            movies += sampleMovie("m3", "Laugh Riot", playlistId = "pl-1", categoryId = "cat-comedy", rating = 7.4)
            movies += sampleMovie("m4", "Deep Ocean", playlistId = "pl-2", categoryId = "cat-docs", rating = 8.9)
        }

        val vm = VodCatalogViewModel(repo, initialMode = VodCatalogMode.MOVIES)
        assertEquals(4, vm.uiState.value.movies.size)

        vm.onAction(VodCatalogAction.SelectCategory("cat-action"))
        assertEquals(listOf("m1", "m2"), vm.uiState.value.movies.map { it.id })

        vm.onAction(VodCatalogAction.SelectSortOrder(VodSortOrder.RATING_DESC))
        assertEquals(listOf("m2", "m1"), vm.uiState.value.movies.map { it.id })
        assertEquals(VodSortOrder.RATING_DESC, repo.movieQueryCalls.last().sort)

        // Switching playlist clears previous category filter and reloads categories for pl-2
        vm.onAction(VodCatalogAction.SelectPlaylist("pl-2"))
        assertNull(vm.uiState.value.selectedCategoryId)
        assertEquals(listOf("cat-docs"), vm.uiState.value.categories.map { it.id })
        assertEquals(listOf("m4"), vm.uiState.value.movies.map { it.id })
    }

    @Test
    fun onDemandMovieDetailFetchesRemoteAndFallsBackToCacheWhenOffline() = runTest {
        val cachedMovie = sampleMovie(
            id = "mov-42",
            title = "Orbital Horizon",
            resumeMs = 1_800_000L,
            durationMs = 7_200_000L,
            isDownloaded = true,
        )
        val repo = FakeVodRepository().apply {
            movieDetails["mov-42"] = cachedMovie
            remoteDetailError = TiviException.Network("https://secret.panel.invalid:8443/player_api.php?password=pw123")
        }

        val vm = VodDetailViewModel(repo, itemId = "mov-42", itemKind = StreamKind.MOVIE)

        // Should try remote first, then fall back to local cache (fetchRemote = false)
        assertEquals(listOf("mov-42" to true, "mov-42" to false), repo.detailMovieFetchCalls)
        val movieUi = vm.uiState.value.movieDetail
        assertNotNull(movieUi)
        assertEquals("Orbital Horizon", movieUi!!.movie.title)
        assertEquals(0.25f, movieUi.resumeProgress, 0.001f)
        assertTrue(movieUi.hasResume)
        assertTrue(movieUi.isDownloaded)
        assertEquals("1h 30m left", movieUi.remainingLabel)

        val banner = vm.uiState.value.errorBanner
        assertNotNull(banner)
        assertFalse(banner!!.contains("secret.panel.invalid"))
        assertFalse(banner.contains("pw123"))
    }

    @Test
    fun seriesDetailProjectsSeasonSwitchingAndEpisodeResumeWatchedDownloadedState() = runTest {
        val series = sampleSeries("ser-1", "Signal Lost")
        val epS1E1 = sampleEpisode(
            id = "ep-1-1",
            seriesId = "ser-1",
            season = 1,
            episode = 1,
            title = "Pilot",
            resumeMs = 3_500_000L,
            durationMs = 3_600_000L,
            isWatched = true,
            isDownloaded = false,
        )
        val epS1E2 = sampleEpisode(
            id = "ep-1-2",
            seriesId = "ser-1",
            season = 1,
            episode = 2,
            title = "Static",
            resumeMs = 900_000L,
            durationMs = 3_600_000L,
            isWatched = false,
            isDownloaded = true,
        )
        val epS2E1 = sampleEpisode(
            id = "ep-2-1",
            seriesId = "ser-1",
            season = 2,
            episode = 1,
            title = "Reboot",
            resumeMs = 0L,
            durationMs = 3_000_000L,
            isWatched = false,
            isDownloaded = false,
        )
        val repo = FakeVodRepository().apply {
            seriesDetails["ser-1"] = VodSeriesDetail(
                series = series,
                // Out of order to verify deterministic season/episode sorting
                episodes = listOf(epS2E1, epS1E2, epS1E1),
                syncRule = DownloadSyncRule(
                    seriesId = "ser-1",
                    playlistId = "pl-1",
                    seriesTitle = "Signal Lost",
                    enabled = true,
                    keepUnwatchedCount = 5u,
                    deleteWatched = false,
                    wifiOnly = true,
                    updatedAt = 1_700_000_000L,
                ),
            )
        }

        val vm = VodDetailViewModel(repo, itemId = "ser-1", itemKind = StreamKind.SERIES)
        val state = vm.uiState.value

        assertEquals(listOf("ser-1" to true), repo.detailSeriesFetchCalls)
        assertEquals(listOf(1, 2), state.seasons)
        assertEquals(1, state.selectedSeason)
        assertEquals(listOf("ep-1-1", "ep-1-2"), state.visibleEpisodes.map { it.episode.id })

        // Verify episode 1 projection (watched)
        val row1 = state.visibleEpisodes[0]
        assertTrue(row1.isWatched)
        assertFalse(row1.hasResume)
        assertFalse(row1.isDownloaded)

        // Verify episode 2 projection (exact resume = 900_000 / 3_600_000 = 0.25, downloaded)
        val row2 = state.visibleEpisodes[1]
        assertFalse(row2.isWatched)
        assertTrue(row2.hasResume)
        assertTrue(row2.isDownloaded)
        assertEquals(0.25f, row2.resumeProgress, 0.0001f)
        assertEquals("45m left", row2.remainingLabel)

        // Next playable episode should prioritize in-progress unwatched ep-1-2
        assertEquals("ep-1-2", state.nextPlayableEpisode?.episode?.id)

        // Loaded sync rule should populate editor state
        assertTrue(state.autoDownloadRule.enabled)
        assertEquals(5, state.autoDownloadRule.keepUnwatchedCount)
        assertFalse(state.autoDownloadRule.deleteWatched)
        assertTrue(state.autoDownloadRule.wifiOnly)

        // Switching to Season 2 projects Season 2 episodes
        vm.onAction(VodDetailAction.SelectSeason(2))
        assertEquals(2, vm.uiState.value.selectedSeason)
        assertEquals(listOf("ep-2-1"), vm.uiState.value.visibleEpisodes.map { it.episode.id })
        assertEquals("50m", vm.uiState.value.visibleEpisodes.single().durationLabel)
    }

    @Test
    fun savingSeriesAutoDownloadRulePersistsAndClosesSheet() = runTest {
        val repo = FakeVodRepository().apply {
            seriesDetails["ser-9"] = VodSeriesDetail(
                series = sampleSeries("ser-9", "Night Watch"),
                episodes = listOf(sampleEpisode("e1", "ser-9", 1, 1)),
                syncRule = null,
            )
        }
        val vm = VodDetailViewModel(
            repository = repo,
            itemId = "ser-9",
            itemKind = StreamKind.SERIES,
            clockNowSecs = { 1_750_000_123L },
        )

        vm.onAction(VodDetailAction.OpenAutoDownloadSheet)
        assertTrue(vm.uiState.value.autoDownloadRule.isSheetOpen)

        vm.onAction(VodDetailAction.SetRuleEnabled(true))
        vm.onAction(VodDetailAction.SetRuleKeepUnwatchedCount(6))
        vm.onAction(VodDetailAction.SetRuleDeleteWatched(true))
        vm.onAction(VodDetailAction.SetRuleWifiOnly(false))
        vm.onAction(VodDetailAction.SaveAutoDownloadRule)

        assertEquals(1, repo.savedSyncRules.size)
        val saved = repo.savedSyncRules.single()
        assertEquals("ser-9", saved.seriesId)
        assertEquals("pl-1", saved.playlistId)
        assertEquals("Night Watch", saved.seriesTitle)
        assertTrue(saved.enabled)
        assertEquals(6u, saved.keepUnwatchedCount)
        assertTrue(saved.deleteWatched)
        assertFalse(saved.wifiOnly)
        assertEquals(1_750_000_123L, saved.updatedAt)

        assertFalse(vm.uiState.value.autoDownloadRule.isSheetOpen)
        assertNotNull(vm.uiState.value.statusMessage)
    }

    @Test
    fun favoriteToggleRevertsOnErrorWithSanitizedBanner() = runTest {
        val repo = FakeVodRepository().apply {
            movieDetails["mov-1"] = sampleMovie("mov-1", "Test Movie", isFavorite = false)
            setFavoriteError = TiviException.Network("https://host.invalid/api?token=secret123")
        }
        val vm = VodDetailViewModel(repo, itemId = "mov-1", itemKind = StreamKind.MOVIE)

        vm.onAction(VodDetailAction.ToggleFavorite)

        assertFalse(vm.uiState.value.isFavorite)
        assertFalse(vm.uiState.value.movieDetail!!.isFavorite)
        val banner = vm.uiState.value.errorBanner
        assertNotNull(banner)
        assertFalse(banner!!.contains("host.invalid"))
        assertFalse(banner.contains("secret123"))
    }
}
