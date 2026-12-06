package app.navi.sadatv.feature.search

import app.navi.sadatv.feature.onboarding.MainDispatcherRule
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import uniffi.tivi_core.SearchHit
import uniffi.tivi_core.SearchResults
import uniffi.tivi_core.SearchScope
import uniffi.tivi_core.StreamKind
import uniffi.tivi_core.TiviException

private data class RecordedSearchCall(
    val query: String,
    val scope: SearchScope,
    val nowTs: Long,
    val limitPerGroup: UInt,
)

private class FakeSearchRepository : SearchRepository {
    val calls = mutableListOf<RecordedSearchCall>()
    var artificialDelayMs: Long = 0L
    var searchError: Throwable? = null

    private val nowTsRef = 1_700_000_000L

    private val allLive = listOf(
        SearchHit(
            id = "ch-star",
            playlistId = "pl-1",
            kind = StreamKind.LIVE,
            title = "Star Sports 1",
            subtitle = "Sports",
            artworkUrl = null,
            channelId = "ch-star",
            startTs = null,
            endTs = null,
            rank = -2.5,
        ),
    )
    private val allEpg = listOf(
        SearchHit(
            id = "ep-live",
            playlistId = "pl-1",
            kind = StreamKind.CATCHUP,
            title = "Starlight News Live",
            subtitle = "News 24",
            artworkUrl = null,
            channelId = "ch-news",
            startTs = nowTsRef - 600L,
            endTs = nowTsRef + 1_200L,
            rank = -1.9,
        ),
        SearchHit(
            id = "ep-past",
            playlistId = "pl-1",
            kind = StreamKind.CATCHUP,
            title = "Starlight Late Show",
            subtitle = "News 24",
            artworkUrl = null,
            channelId = "ch-news",
            startTs = nowTsRef - 7_200L,
            endTs = nowTsRef - 3_600L,
            rank = -1.4,
        ),
    )
    private val allMovies = listOf(
        SearchHit(
            id = "mov-star",
            playlistId = "pl-1",
            kind = StreamKind.MOVIE,
            title = "Star Voyager",
            subtitle = "Sci-Fi",
            artworkUrl = null,
            channelId = null,
            startTs = null,
            endTs = null,
            rank = -2.1,
        ),
    )
    private val allSeries = listOf(
        SearchHit(
            id = "ser-star",
            playlistId = "pl-1",
            kind = StreamKind.SERIES,
            title = "Starborn Chronicles",
            subtitle = "Drama",
            artworkUrl = null,
            channelId = null,
            startTs = null,
            endTs = null,
            rank = -1.8,
        ),
    )

    override suspend fun search(
        query: String,
        scope: SearchScope,
        includeHidden: Boolean,
        nowTs: Long,
        limitPerGroup: UInt,
    ): SearchResults {
        if (artificialDelayMs > 0L) {
            delay(artificialDelayMs)
        }
        calls += RecordedSearchCall(query, scope, nowTs, limitPerGroup)
        searchError?.let { throw it }

        val match: (SearchHit) -> Boolean = { hit ->
            hit.title.contains(query, ignoreCase = true) ||
                (hit.subtitle?.contains(query, ignoreCase = true) == true)
        }
        return SearchResults(
            liveHits = if (scope == SearchScope.ALL || scope == SearchScope.LIVE) allLive.filter(match) else emptyList(),
            epgHits = if (scope == SearchScope.ALL || scope == SearchScope.EPG) allEpg.filter(match) else emptyList(),
            movieHits = if (scope == SearchScope.ALL || scope == SearchScope.MOVIE) allMovies.filter(match) else emptyList(),
            seriesHits = if (scope == SearchScope.ALL || scope == SearchScope.SERIES) allSeries.filter(match) else emptyList(),
            elapsedMs = 4uL,
        )
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class SearchViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule(testDispatcher)

    @Test
    fun queryInputDebouncesFor120MsAndCancelsStaleSearches() = runTest(testDispatcher) {
        val repo = FakeSearchRepository()
        val vm = SearchViewModel(repo, clockNowSecs = { 1_700_000_000L })

        vm.onAction(SearchAction.UpdateQuery("st"))
        advanceTimeBy(80L)
        runCurrent()
        assertTrue(repo.calls.isEmpty())

        // Typing again at 80ms cancels the prior pending 120ms timer
        vm.onAction(SearchAction.UpdateQuery("star"))
        advanceTimeBy(119L)
        runCurrent()
        assertTrue(repo.calls.isEmpty())

        // At 120ms after the second keystroke, only "star" executes
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(1, repo.calls.size)
        assertEquals("star", repo.calls.single().query)
        assertEquals(SearchScope.ALL, repo.calls.single().scope)
        assertEquals(25u, repo.calls.single().limitPerGroup)

        val results = vm.uiState.value.results
        assertNotNull(results)
        assertEquals(1, results!!.liveHits.size)
        assertEquals(2, results.epgHits.size)
        assertEquals(1, results.movieHits.size)
        assertEquals(1, results.seriesHits.size)
        assertEquals(4uL, results.elapsedMs)
        assertEquals(5, vm.uiState.value.totalHitCount)
    }

    @Test
    fun switchingSearchScopeQueriesFilteredGroupImmediately() = runTest(testDispatcher) {
        val repo = FakeSearchRepository()
        val vm = SearchViewModel(repo, clockNowSecs = { 1_700_000_000L })

        vm.onAction(SearchAction.UpdateQuery("star"))
        advanceTimeBy(120L)
        runCurrent()
        assertEquals(1, repo.calls.size)

        vm.onAction(SearchAction.SelectScope(SearchScope.EPG))
        runCurrent()
        assertEquals(2, repo.calls.size)
        assertEquals(SearchScope.EPG, repo.calls.last().scope)
        val epgResults = vm.uiState.value.results!!
        assertTrue(epgResults.liveHits.isEmpty())
        assertEquals(2, epgResults.epgHits.size)
        assertTrue(epgResults.movieHits.isEmpty())
        assertTrue(epgResults.seriesHits.isEmpty())

        vm.onAction(SearchAction.SelectScope(SearchScope.MOVIE))
        runCurrent()
        assertEquals(SearchScope.MOVIE, repo.calls.last().scope)
        assertEquals(listOf("mov-star"), vm.uiState.value.results!!.movieHits.map { it.id })

        vm.onAction(SearchAction.SelectScope(SearchScope.SERIES))
        runCurrent()
        assertEquals(SearchScope.SERIES, repo.calls.last().scope)
        assertEquals(listOf("ser-star"), vm.uiState.value.results!!.seriesHits.map { it.id })

        vm.onAction(SearchAction.SelectScope(SearchScope.LIVE))
        runCurrent()
        assertEquals(SearchScope.LIVE, repo.calls.last().scope)
        assertEquals(listOf("ch-star"), vm.uiState.value.results!!.liveHits.map { it.id })
    }

    @Test
    fun blankQueryClearsResultsAndCancelsPendingDebounce() = runTest(testDispatcher) {
        val repo = FakeSearchRepository()
        val vm = SearchViewModel(repo, clockNowSecs = { 1_700_000_000L })

        vm.onAction(SearchAction.UpdateQuery("star"))
        advanceTimeBy(120L)
        runCurrent()
        assertNotNull(vm.uiState.value.results)
        assertTrue(vm.uiState.value.hasSearched)

        // Blank query clears immediately
        vm.onAction(SearchAction.UpdateQuery("   "))
        runCurrent()
        assertNull(vm.uiState.value.results)
        assertFalse(vm.uiState.value.hasSearched)
        assertFalse(vm.uiState.value.isSearching)

        // Pending search cancelled by ClearQuery before 120ms fires
        vm.onAction(SearchAction.UpdateQuery("star"))
        advanceTimeBy(50L)
        vm.onAction(SearchAction.ClearQuery)
        advanceTimeBy(200L)
        runCurrent()
        assertEquals(1, repo.calls.size)
        assertEquals("", vm.uiState.value.query)
        assertNull(vm.uiState.value.results)
    }

    @Test
    fun classifiesEpgLiveNowCatchupAndUpcomingCorrectly() {
        val nowTs = 1_700_000_000L
        val liveHit = SearchHit("e1", "pl-1", StreamKind.CATCHUP, "Live", null, null, "c1", nowTs - 100L, nowTs + 500L, -1.0)
        val catchupHit = SearchHit("e2", "pl-1", StreamKind.CATCHUP, "Past", null, null, "c1", nowTs - 2000L, nowTs - 100L, -1.0)
        val upcomingHit = SearchHit("e3", "pl-1", StreamKind.CATCHUP, "Future", null, null, "c1", nowTs + 600L, nowTs + 1200L, -1.0)

        assertEquals(EpgHitTiming.LIVE_NOW, SearchHitClassifier.classifyEpgTiming(liveHit, nowTs))
        assertEquals(EpgHitTiming.CATCHUP, SearchHitClassifier.classifyEpgTiming(catchupHit, nowTs))
        assertEquals(EpgHitTiming.UPCOMING, SearchHitClassifier.classifyEpgTiming(upcomingHit, nowTs))
    }

    @Test
    fun searchErrorsAreSanitized() = runTest(testDispatcher) {
        val repo = FakeSearchRepository().apply {
            searchError = TiviException.Network("failed https://secret.example/fts?password=p1")
        }
        val vm = SearchViewModel(repo, clockNowSecs = { 1_700_000_000L })

        vm.onAction(SearchAction.UpdateQuery("star"))
        advanceTimeBy(120L)
        runCurrent()

        val banner = vm.uiState.value.errorBanner
        assertNotNull(banner)
        assertFalse(banner!!.contains("secret.example"))
        assertFalse(banner.contains("p1"))
        assertTrue(banner.contains("[redacted-url]"))
    }
}
