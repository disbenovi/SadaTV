package app.navi.sadatv.feature.home

import app.navi.sadatv.feature.onboarding.MainDispatcherRule
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import uniffi.tivi_core.CatchupMode
import uniffi.tivi_core.ChannelNowNext
import uniffi.tivi_core.ContinueWatchingItem
import uniffi.tivi_core.EpgProgram
import uniffi.tivi_core.LiveChannel
import uniffi.tivi_core.PlaylistKind
import uniffi.tivi_core.PlaylistSummary
import uniffi.tivi_core.RecentChannelItem
import uniffi.tivi_core.StreamKind
import uniffi.tivi_core.TiviException
import uniffi.tivi_core.VodMovie

private class FakeHomeRepository : HomeRepository {
    val playlists = mutableListOf<PlaylistSummary>()
    val continueWatchingItems = mutableListOf<ContinueWatchingItem>()
    val favoriteChannels = mutableListOf<LiveChannel>()
    val recentChannels = mutableListOf<RecentChannelItem>()
    val newlyAddedMovies = mutableListOf<VodMovie>()
    val nowNextByChannel = mutableMapOf<String, ChannelNowNext>()

    var loadError: Throwable? = null
    var setFavoriteError: Throwable? = null
    var queryCalls: Int = 0

    override suspend fun listPlaylists(): List<PlaylistSummary> {
        loadError?.let { throw it }
        queryCalls++
        return playlists.toList()
    }

    override suspend fun listContinueWatching(
        includeHidden: Boolean,
        limit: UInt,
    ): List<ContinueWatchingItem> {
        loadError?.let { throw it }
        return continueWatchingItems.take(limit.toInt())
    }

    override suspend fun listFavoriteChannels(includeHidden: Boolean): List<LiveChannel> {
        loadError?.let { throw it }
        return favoriteChannels.toList()
    }

    override suspend fun listRecentLiveChannels(
        includeHidden: Boolean,
        nowTs: Long,
        limit: UInt,
    ): List<RecentChannelItem> {
        loadError?.let { throw it }
        return recentChannels.take(limit.toInt())
    }

    override suspend fun queryNewlyAddedVod(includeHidden: Boolean, limit: UInt): List<VodMovie> {
        loadError?.let { throw it }
        return newlyAddedMovies.take(limit.toInt())
    }

    override suspend fun getNowNext(channelIds: List<String>, nowTs: Long): List<ChannelNowNext> {
        return channelIds.mapNotNull { nowNextByChannel[it] }
    }

    override suspend fun setFavorite(playlistId: String, streamId: String, isFavorite: Boolean) {
        setFavoriteError?.let { throw it }
        if (!isFavorite) {
            favoriteChannels.removeAll { it.id == streamId }
        }
    }
}

private fun sampleLiveChannel(
    id: String,
    name: String,
    isFavorite: Boolean = false,
): LiveChannel = LiveChannel(
    id = id,
    playlistId = "pl-1",
    providerStreamId = id,
    categoryId = "cat-1",
    categoryName = "General",
    name = name,
    streamNumber = 101,
    logoUrl = "https://cdn.example.invalid/$id.png",
    epgChannelId = id,
    catchupMode = CatchupMode.XTREAM,
    catchupDays = 3,
    isFavorite = isFavorite,
    isHidden = false,
    sortOrder = 1,
)

private fun sampleProgram(
    id: String,
    channelId: String,
    title: String,
    startTs: Long,
    endTs: Long,
): EpgProgram = EpgProgram(
    id = id,
    channelId = channelId,
    epgChannelId = channelId,
    title = title,
    description = null,
    category = "News",
    startTs = startTs,
    endTs = endTs,
    hasCatchup = true,
)

private fun sampleMovie(id: String, title: String): VodMovie = VodMovie(
    id = id,
    playlistId = "pl-1",
    providerStreamId = id,
    categoryId = "cat-vod",
    categoryName = "Sci-Fi",
    title = title,
    posterUrl = "https://cdn.example.invalid/$id.jpg",
    backdropUrl = null,
    plot = null,
    cast = null,
    genre = "Sci-Fi",
    year = 2025,
    rating = 8.4,
    durationSecs = 7200L,
    containerExtension = "mp4",
    isFavorite = false,
    resumePositionMs = 0L,
    durationMs = 7_200_000L,
    isWatched = false,
    isDownloaded = false,
    addedAt = 1_700_000_000L,
)

@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun aggregatesContinueWatchingFavoritesRecentLiveOnNowAndVod() = runTest {
        val nowTs = 1_700_001_000L
        val chFav = sampleLiveChannel("ch-fav", "BBC News", isFavorite = true)
        val chRecent = sampleLiveChannel("ch-recent", "EuroSport", isFavorite = false)
        val favProg = sampleProgram("p-fav", "ch-fav", "World Tonight", nowTs - 600L, nowTs + 1_200L)
        val recentProg = sampleProgram("p-rec", "ch-recent", "Grand Prix Live", nowTs - 300L, nowTs + 1_500L)

        val repo = FakeHomeRepository().apply {
            playlists += PlaylistSummary(
                id = "pl-1",
                name = "Demo",
                kind = PlaylistKind.M3U,
                serverHost = "https://example.invalid",
                hasCustomEpg = false,
                userAgent = null,
                epgOffsetMinutes = 0,
                allowCleartextHttp = false,
                liveCount = 10u,
                movieCount = 5u,
                seriesCount = 2u,
                lastRefreshedAt = nowTs,
                lastEpgRefreshedAt = nowTs,
                enabled = true,
            )
            continueWatchingItems += ContinueWatchingItem(
                streamId = "mov-resume",
                playlistId = "pl-1",
                kind = StreamKind.MOVIE,
                title = "Orbital Horizon",
                subtitle = "Sci-Fi",
                artworkUrl = null,
                seriesId = null,
                positionMs = 1_800_000L,
                durationMs = 7_200_000L,
                lastWatchedAt = nowTs - 120L,
            )
            favoriteChannels += chFav
            recentChannels += listOf(
                RecentChannelItem(chRecent, nowTs - 60L, recentProg),
                RecentChannelItem(chFav, nowTs - 200L, favProg),
            )
            nowNextByChannel["ch-fav"] = ChannelNowNext("ch-fav", favProg, null)
            newlyAddedMovies += sampleMovie("mov-new-1", "Solaris Echo")
        }

        val vm = HomeViewModel(repo, clockNowSecs = { nowTs })
        val state = vm.uiState.value

        assertFalse(state.isLoading)
        assertTrue(state.hasPlaylists)
        assertFalse(state.isAllContentEmpty)
        assertEquals(listOf("mov-resume"), state.continueWatching.map { it.streamId })
        assertEquals(listOf("ch-fav"), state.favoriteChannels.map { it.id })
        assertEquals(2, state.recentChannels.size)
        // Deduplicated On-Now highlights across recent + favorite channels
        assertEquals(listOf("ch-recent", "ch-fav"), state.onNowHighlights.map { it.channel.id })
        assertEquals(listOf("mov-new-1"), state.newlyAddedVod.map { it.id })
        assertEquals(0.25f, HomeProgressMath.watchProgress(1_800_000L, 7_200_000L), 0.001f)
        assertEquals(0.333f, HomeProgressMath.programProgress(favProg.startTs, favProg.endTs, nowTs), 0.01f)
    }

    @Test
    fun refreshAfterPlaybackUpdatesRailsReactively() = runTest {
        var nowTs = 1_700_000_000L
        val repo = FakeHomeRepository()
        val vm = HomeViewModel(repo, clockNowSecs = { nowTs })

        assertTrue(vm.uiState.value.isAllContentEmpty)

        // Simulate playback recording new continue watching & recent channel
        nowTs += 300L
        repo.continueWatchingItems += ContinueWatchingItem(
            streamId = "ep-42",
            playlistId = "pl-1",
            kind = StreamKind.EPISODE,
            title = "Pilot",
            subtitle = "Foundation • S01E01",
            artworkUrl = null,
            seriesId = "ser-1",
            positionMs = 600_000L,
            durationMs = 3_000_000L,
            lastWatchedAt = nowTs,
        )
        repo.recentChannels += RecentChannelItem(
            channel = sampleLiveChannel("ch-9", "CNN"),
            lastWatchedAt = nowTs,
            nowProgram = sampleProgram("p-9", "ch-9", "Breaking Hour", nowTs - 100L, nowTs + 1_700L),
        )

        vm.refreshAfterPlayback()

        val refreshed = vm.uiState.value
        assertEquals(listOf("ep-42"), refreshed.continueWatching.map { it.streamId })
        assertEquals(listOf("ch-9"), refreshed.recentChannels.map { it.channel.id })
        assertEquals("Breaking Hour", refreshed.onNowHighlights.single().program.title)
        assertEquals(nowTs, refreshed.nowTs)
    }

    @Test
    fun favoriteToggleFailureRevertsAndSanitizesError() = runTest {
        val favChannel = sampleLiveChannel("ch-1", "Discovery", isFavorite = true)
        val repo = FakeHomeRepository().apply {
            favoriteChannels += favChannel
            setFavoriteError = TiviException.Network(
                reason = "timeout contacting https://secret.provider.local:8443/api?username=bob&password=pw123&token=t99",
            )
        }
        val vm = HomeViewModel(repo, clockNowSecs = { 1_700_000_000L })

        vm.onAction(HomeAction.ToggleFavorite(favChannel))

        assertEquals(listOf("ch-1"), vm.uiState.value.favoriteChannels.map { it.id })
        val banner = vm.uiState.value.errorBanner
        assertNotNull(banner)
        assertFalse(banner!!.contains("secret.provider.local"))
        assertFalse(banner.contains("bob"))
        assertFalse(banner.contains("pw123"))
        assertFalse(banner.contains("t99"))
        assertTrue(banner.contains("[redacted-url]"))

        vm.onAction(HomeAction.DismissError)
        assertNull(vm.uiState.value.errorBanner)
    }

    @Test
    fun loadFailureExposesSanitizedErrorBanner() = runTest {
        val repo = FakeHomeRepository().apply {
            loadError = TiviException.Storage("db error for https://internal.host/db?token=secret")
        }
        val vm = HomeViewModel(repo, clockNowSecs = { 1_700_000_000L })

        val banner = vm.uiState.value.errorBanner
        assertNotNull(banner)
        assertFalse(banner!!.contains("internal.host"))
        assertFalse(banner.contains("secret"))
        assertFalse(vm.uiState.value.isLoading)
    }

    @Test
    fun tapActionsEmitExpectedEffects() = runTest {
        val ch1 = sampleLiveChannel("ch-1", "Channel 1")
        val ch2 = sampleLiveChannel("ch-2", "Channel 2")
        val cw = ContinueWatchingItem(
            streamId = "mov-1",
            playlistId = "pl-1",
            kind = StreamKind.MOVIE,
            title = "Arrival",
            subtitle = null,
            artworkUrl = null,
            seriesId = null,
            positionMs = 100_000L,
            durationMs = 3_000_000L,
            lastWatchedAt = 1_700_000_000L,
        )
        val movie = sampleMovie("mov-2", "Dune")
        val repo = FakeHomeRepository().apply {
            favoriteChannels += listOf(ch1, ch2)
            continueWatchingItems += cw
            newlyAddedMovies += movie
        }
        val vm = HomeViewModel(repo, clockNowSecs = { 1_700_000_000L })

        val cwDeferred = async(start = CoroutineStart.UNDISPATCHED) { vm.effects.first() }
        vm.onAction(HomeAction.ResumeContinueWatching(cw))
        assertEquals(HomeEffect.LaunchContinueWatching(cw), cwDeferred.await())

        val chDeferred = async(start = CoroutineStart.UNDISPATCHED) { vm.effects.first() }
        vm.onAction(HomeAction.PlayChannel(ch2, listOf(ch1, ch2)))
        assertEquals(HomeEffect.LaunchChannels(listOf(ch1, ch2), 1), chDeferred.await())

        val movDeferred = async(start = CoroutineStart.UNDISPATCHED) { vm.effects.first() }
        vm.onAction(HomeAction.OpenMovie(movie))
        assertEquals(HomeEffect.OpenMovieDetail("mov-2"), movDeferred.await())
    }
}
