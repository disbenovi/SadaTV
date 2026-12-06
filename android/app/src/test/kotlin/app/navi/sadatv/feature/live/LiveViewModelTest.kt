package app.navi.sadatv.feature.live

import app.navi.sadatv.feature.onboarding.MainDispatcherRule
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import uniffi.tivi_core.CatchupMode
import uniffi.tivi_core.CategoryItem
import uniffi.tivi_core.ChannelNowNext
import uniffi.tivi_core.CustomGroup
import uniffi.tivi_core.EpgChannelWindow
import uniffi.tivi_core.EpgProgram
import uniffi.tivi_core.LiveChannel
import uniffi.tivi_core.PlaylistKind
import uniffi.tivi_core.PlaylistSummary
import uniffi.tivi_core.StreamKind
import uniffi.tivi_core.TiviException
import uniffi.tivi_core.VirtualChannel
import uniffi.tivi_core.VirtualChannelEntry
import uniffi.tivi_core.VirtualChannelItemInput
import uniffi.tivi_core.VirtualNowPlaying
import uniffi.tivi_core.VodMovie

private class FakeLiveRepository : LiveRepository {
    val channels = mutableListOf<LiveChannel>()
    val categories = mutableListOf<CategoryItem>()
    val customGroups = mutableListOf<CustomGroup>()
    val epgPrograms = mutableMapOf<String, List<EpgProgram>>()
    val virtualChannels = mutableListOf<VirtualChannel>()
    val queriedEpgBatches = mutableListOf<List<String>>()
    val queriedFilters = mutableListOf<Pair<String?, String?>>() // categoryId to customGroupId
    var setFavoriteError: Throwable? = null

    override suspend fun listPlaylists(): List<PlaylistSummary> = listOf(
        PlaylistSummary(
            id = "pl-1",
            name = "Demo",
            kind = PlaylistKind.M3U,
            serverHost = "https://example.invalid",
            hasCustomEpg = false,
            userAgent = null,
            epgOffsetMinutes = 0,
            allowCleartextHttp = false,
            liveCount = channels.size.toUInt(),
            movieCount = 1u,
            seriesCount = 0u,
            lastRefreshedAt = 1_700_000_000L,
            lastEpgRefreshedAt = null,
            enabled = true,
        ),
    )

    override suspend fun listCategories(playlistId: String?, includeHidden: Boolean): List<CategoryItem> =
        categories.toList()

    override suspend fun listCustomGroups(includeHidden: Boolean): List<CustomGroup> =
        customGroups.toList()

    override suspend fun queryLiveChannels(
        playlistId: String?,
        categoryId: String?,
        customGroupId: String?,
        includeHidden: Boolean,
        query: String?,
        limit: UInt,
        offset: UInt,
    ): List<LiveChannel> {
        queriedFilters += categoryId to customGroupId
        return channels.filter { ch ->
            (categoryId == null || ch.categoryId == categoryId) &&
                (customGroupId == null || ch.id == "ch-1") &&
                (query == null || ch.name.contains(query, ignoreCase = true))
        }.drop(offset.toInt()).take(limit.toInt())
    }

    override suspend fun listFavoriteChannels(includeHidden: Boolean): List<LiveChannel> =
        channels.filter { it.isFavorite }

    override suspend fun getNowNext(channelIds: List<String>, nowTs: Long): List<ChannelNowNext> =
        channelIds.map { id -> ChannelNowNext(id, epgPrograms[id]?.firstOrNull(), null) }

    override suspend fun queryEpgWindow(
        channelIds: List<String>,
        startTs: Long,
        endTs: Long,
    ): List<EpgChannelWindow> {
        queriedEpgBatches += channelIds
        return channelIds.mapNotNull { id ->
            val ch = channels.firstOrNull { it.id == id } ?: return@mapNotNull null
            EpgChannelWindow(ch, epgPrograms[id].orEmpty())
        }
    }

    override suspend fun setFavorite(playlistId: String, streamId: String, isFavorite: Boolean) {
        setFavoriteError?.let { throw it }
        val idx = channels.indexOfFirst { it.id == streamId }
        if (idx >= 0) {
            channels[idx] = channels[idx].copy(isFavorite = isFavorite)
        }
    }

    override suspend fun listVirtualChannels(): List<VirtualChannel> = virtualChannels.toList()

    override suspend fun createVirtualChannel(
        name: String,
        logoUrl: String?,
        epochStartTs: Long,
        items: List<VirtualChannelItemInput>,
    ): VirtualChannel {
        val created = VirtualChannel(
            id = "vc-${virtualChannels.size + 1}",
            name = name,
            logoUrl = logoUrl,
            epochStartTs = epochStartTs,
            totalDurationSecs = items.size * 3_600L,
            itemCount = items.size.toUInt(),
        )
        virtualChannels += created
        return created
    }

    override suspend fun deleteVirtualChannel(virtualChannelId: String) {
        virtualChannels.removeAll { it.id == virtualChannelId }
    }

    override suspend fun resolveVirtualChannelNow(
        virtualChannelId: String,
        nowTs: Long,
    ): VirtualNowPlaying {
        return VirtualNowPlaying(
            virtualChannelId = virtualChannelId,
            entry = VirtualChannelEntry(
                id = "vce-1",
                virtualChannelId = virtualChannelId,
                streamId = "mov-1",
                kind = StreamKind.MOVIE,
                title = "Sci-Fi Feature",
                durationSecs = 3_600L,
                sortOrder = 1,
            ),
            seekOffsetMs = 450_000L,
            endsAtTs = nowTs + 3_150L,
            nextEntry = null,
        )
    }

    override suspend fun queryVodMovies(
        playlistId: String?,
        includeHidden: Boolean,
        limit: UInt,
        offset: UInt,
    ): List<VodMovie> = emptyList()
}

private fun sampleChannel(
    id: String,
    name: String,
    categoryId: String = "cat-news",
    isFavorite: Boolean = false,
    catchupMode: CatchupMode = CatchupMode.XTREAM,
): LiveChannel = LiveChannel(
    id = id,
    playlistId = "pl-1",
    providerStreamId = id,
    categoryId = categoryId,
    categoryName = if (categoryId == "cat-news") "News" else "Sports",
    name = name,
    streamNumber = 10,
    logoUrl = null,
    epgChannelId = id,
    catchupMode = catchupMode,
    catchupDays = 3,
    isFavorite = isFavorite,
    isHidden = false,
    sortOrder = 1,
)

@OptIn(ExperimentalCoroutinesApi::class)
class LiveViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun epgViewportMathBoundsVisibleBatchAndDetectsCatchup() {
        val channels = (1..200).map { sampleChannel("ch-$it", "Channel $it") }
        val batch = EpgViewportMath.visibleBatchToFetch(
            channels = channels,
            firstVisibleIndex = 10,
            lastVisibleIndex = 18,
            alreadyLoadedChannelIds = setOf("ch-11", "ch-12"),
            bufferRows = 4,
            maxBatchSize = 10,
        )
        assertEquals(10, batch.size)
        assertFalse(batch.contains("ch-11"))
        assertFalse(batch.contains("ch-12"))
        assertEquals("ch-7", batch.first())

        val pastProgram = EpgProgram(
            id = "p1",
            channelId = "ch-1",
            epgChannelId = "ch-1",
            title = "Morning News",
            description = null,
            category = null,
            startTs = 1_000L,
            endTs = 2_000L,
            hasCatchup = true,
        )
        assertTrue(EpgViewportMath.isCatchupEligible(channels.first(), pastProgram, nowTs = 2_500L))
        assertFalse(EpgViewportMath.isCatchupEligible(channels.first(), pastProgram, nowTs = 1_500L))

        val (start, end) = EpgViewportMath.defaultWindow(1_700_000_900L)
        assertEquals(EpgViewportMath.DEFAULT_WINDOW_SPAN_SECS, end - start)
        assertEquals(0L, start % EpgViewportMath.HALF_HOUR_SECS)
    }

    @Test
    fun categoryAndCustomGroupSwitchingQueriesCorrectFilters() = runTest {
        val repo = FakeLiveRepository().apply {
            categories += CategoryItem("cat-news", "pl-1", StreamKind.LIVE, "News", 1u, 1, false, false)
            categories += CategoryItem("cat-sports", "pl-1", StreamKind.LIVE, "Sports", 1u, 2, false, false)
            customGroups += CustomGroup("grp-1", "Weekend", 1, 1u, false, false)
            channels += sampleChannel("ch-1", "News 24", categoryId = "cat-news")
            channels += sampleChannel("ch-2", "Sports HD", categoryId = "cat-sports")
        }
        val vm = LiveViewModel(repo, clockNowSecs = { 1_700_000_000L }, searchDebounceMs = 0L)

        vm.onAction(LiveAction.SelectFilter(LiveFilter.Category("cat-sports", "Sports")))
        assertEquals(listOf("ch-2"), vm.uiState.value.channels.map { it.id })

        vm.onAction(LiveAction.SelectFilter(LiveFilter.CustomGroup("grp-1", "Weekend")))
        assertEquals(listOf("ch-1"), vm.uiState.value.channels.map { it.id })
        assertTrue(repo.queriedFilters.contains(null to "grp-1"))
    }

    @Test
    fun switchingToEpgGuideQueriesOnlyVisibleBatchAndEmitsCatchupEffect() = runTest {
        val repo = FakeLiveRepository().apply {
            (1..120).forEach { i ->
                channels += sampleChannel("ch-$i", "Channel $i")
            }
            epgPrograms["ch-1"] = listOf(
                EpgProgram(
                    id = "prog-1",
                    channelId = "ch-1",
                    epgChannelId = "ch-1",
                    title = "Replay Show",
                    description = null,
                    category = null,
                    startTs = 1_699_996_400L,
                    endTs = 1_699_999_000L,
                    hasCatchup = true,
                ),
            )
        }
        val vm = LiveViewModel(repo, clockNowSecs = { 1_700_000_000L }, searchDebounceMs = 0L)

        vm.onAction(LiveAction.SetViewMode(LiveViewMode.EPG_GUIDE))
        assertTrue(repo.queriedEpgBatches.isNotEmpty())
        assertTrue(repo.queriedEpgBatches.first().size <= 30)
        assertEquals("Replay Show", vm.uiState.value.epgProgramsByChannelId["ch-1"]?.single()?.title)

        val effectDeferred = async(start = CoroutineStart.UNDISPATCHED) { vm.effects.first() }
        val prog = vm.uiState.value.epgProgramsByChannelId["ch-1"]!!.single()
        vm.onAction(LiveAction.PlayCatchup(repo.channels.first(), prog))
        val effect = effectDeferred.await() as LiveEffect.LaunchCatchup
        assertEquals("prog-1", effect.program.id)
    }

    @Test
    fun virtualChannelCreationAndResolutionUpdatesState() = runTest {
        val repo = FakeLiveRepository().apply {
            channels += sampleChannel("ch-1", "Channel 1")
        }
        val vm = LiveViewModel(repo, clockNowSecs = { 1_700_000_000L }, searchDebounceMs = 0L)

        vm.onAction(
            LiveAction.CreateVirtualChannel(
                name = "24/7 Movies",
                items = listOf(VirtualChannelItemInput("mov-1", StreamKind.MOVIE)),
            ),
        )

        assertEquals(1, vm.uiState.value.virtualChannels.size)
        val vc = vm.uiState.value.virtualChannels.single()
        assertEquals("24/7 Movies", vc.name)
        val resolved = vm.uiState.value.virtualNowPlaying[vc.id]
        assertNotNull(resolved)
        assertEquals(450_000L, resolved!!.seekOffsetMs)
    }

    @Test
    fun favoriteToggleRevertsAndSanitizesErrorOnFailure() = runTest {
        val repo = FakeLiveRepository().apply {
            channels += sampleChannel("ch-1", "Channel 1", isFavorite = false)
            setFavoriteError = TiviException.Network("https://secret.host/api?token=abc")
        }
        val vm = LiveViewModel(repo, clockNowSecs = { 1_700_000_000L }, searchDebounceMs = 0L)

        vm.onAction(LiveAction.ToggleFavorite(repo.channels.first()))

        assertFalse(vm.uiState.value.channels.single().isFavorite)
        val banner = vm.uiState.value.errorBanner
        assertNotNull(banner)
        assertFalse(banner!!.contains("secret.host"))
        assertFalse(banner.contains("token=abc"))
    }
}
