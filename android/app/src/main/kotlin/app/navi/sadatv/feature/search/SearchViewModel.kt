package app.navi.sadatv.feature.search

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.navi.sadatv.core.ErrorSanitizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.tivi_core.SearchHit
import uniffi.tivi_core.SearchResults
import uniffi.tivi_core.SearchScope
import uniffi.tivi_core.TiviEngineInterface

interface SearchRepository {
    suspend fun search(
        query: String,
        scope: SearchScope,
        includeHidden: Boolean = false,
        nowTs: Long,
        limitPerGroup: UInt = 25u,
    ): SearchResults
}

class RustSearchRepository(
    private val engine: TiviEngineInterface,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : SearchRepository {

    override suspend fun search(
        query: String,
        scope: SearchScope,
        includeHidden: Boolean,
        nowTs: Long,
        limitPerGroup: UInt,
    ): SearchResults = withContext(ioDispatcher) {
        engine.search(
            query = query,
            scope = scope,
            includeHidden = includeHidden,
            nowTs = nowTs,
            limitPerGroup = limitPerGroup,
        )
    }
}

enum class EpgHitTiming {
    LIVE_NOW,
    CATCHUP,
    UPCOMING,
}

object SearchHitClassifier {
    fun classifyEpgTiming(hit: SearchHit, nowTs: Long): EpgHitTiming {
        val start = hit.startTs
        val end = hit.endTs
        return when {
            start != null && end != null && nowTs in start until end -> EpgHitTiming.LIVE_NOW
            end != null && end <= nowTs -> EpgHitTiming.CATCHUP
            else -> EpgHitTiming.UPCOMING
        }
    }
}

data class SearchUiState(
    val query: String = "",
    val scope: SearchScope = SearchScope.ALL,
    val isSearching: Boolean = false,
    val results: SearchResults? = null,
    val hasSearched: Boolean = false,
    val nowTs: Long = 0L,
    val errorBanner: String? = null,
) {
    val totalHitCount: Int
        get() = results?.let {
            it.liveHits.size + it.epgHits.size + it.movieHits.size + it.seriesHits.size
        } ?: 0

    val isEmptyResult: Boolean
        get() = hasSearched && !isSearching && results != null && totalHitCount == 0
}

sealed interface SearchAction {
    data class UpdateQuery(val query: String) : SearchAction
    data class SelectScope(val scope: SearchScope) : SearchAction
    data object ClearQuery : SearchAction
    data object Retry : SearchAction
    data object DismissError : SearchAction
}

class SearchViewModel(
    private val repository: SearchRepository,
    private val clockNowSecs: () -> Long = { System.currentTimeMillis() / 1_000L },
    private val includeHidden: Boolean = false,
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        SearchUiState(nowTs = clockNowSecs()),
    )
    val uiState: StateFlow<SearchUiState> = _uiState.asStateFlow()

    private var searchJob: Job? = null
    private var latestRequestId: Long = 0L

    fun onAction(action: SearchAction) {
        when (action) {
            is SearchAction.UpdateQuery -> handleQueryChanged(action.query)
            is SearchAction.SelectScope -> handleScopeSelected(action.scope)
            is SearchAction.ClearQuery -> handleQueryChanged("")
            is SearchAction.Retry -> {
                val trimmed = _uiState.value.query.trim()
                if (trimmed.isNotEmpty()) {
                    launchSearch(
                        query = trimmed,
                        scope = _uiState.value.scope,
                        withDebounce = false,
                    )
                }
            }
            is SearchAction.DismissError -> _uiState.update { it.copy(errorBanner = null) }
        }
    }

    private fun handleQueryChanged(rawQuery: String) {
        val trimmed = rawQuery.trim()
        if (trimmed.isEmpty()) {
            searchJob?.cancel()
            latestRequestId++
            _uiState.update {
                it.copy(
                    query = rawQuery,
                    isSearching = false,
                    results = null,
                    hasSearched = false,
                    errorBanner = null,
                )
            }
            return
        }

        _uiState.update { it.copy(query = rawQuery, errorBanner = null) }
        launchSearch(
            query = trimmed,
            scope = _uiState.value.scope,
            withDebounce = true,
        )
    }

    private fun handleScopeSelected(scope: SearchScope) {
        if (_uiState.value.scope == scope) return
        _uiState.update { it.copy(scope = scope, errorBanner = null) }
        val trimmed = _uiState.value.query.trim()
        if (trimmed.isNotEmpty()) {
            launchSearch(
                query = trimmed,
                scope = scope,
                withDebounce = false,
            )
        }
    }

    private fun launchSearch(
        query: String,
        scope: SearchScope,
        withDebounce: Boolean,
    ) {
        searchJob?.cancel()
        val requestId = ++latestRequestId
        searchJob = viewModelScope.launch {
            if (withDebounce && debounceMs > 0L) {
                delay(debounceMs)
            }
            if (requestId != latestRequestId) return@launch

            _uiState.update { it.copy(isSearching = true, errorBanner = null) }
            try {
                val nowTs = clockNowSecs()
                val searchResults = repository.search(
                    query = query,
                    scope = scope,
                    includeHidden = includeHidden,
                    nowTs = nowTs,
                    limitPerGroup = DEFAULT_LIMIT_PER_GROUP,
                )
                if (requestId != latestRequestId) return@launch
                _uiState.update {
                    it.copy(
                        isSearching = false,
                        results = searchResults,
                        hasSearched = true,
                        nowTs = nowTs,
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (requestId != latestRequestId) return@launch
                _uiState.update {
                    it.copy(
                        isSearching = false,
                        hasSearched = true,
                        errorBanner = ErrorSanitizer.toUserMessage(t),
                    )
                }
            }
        }
    }

    companion object {
        const val DEFAULT_DEBOUNCE_MS = 120L
        const val DEFAULT_LIMIT_PER_GROUP = 25u
    }
}
