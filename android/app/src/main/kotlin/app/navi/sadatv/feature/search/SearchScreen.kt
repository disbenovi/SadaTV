package app.navi.sadatv.feature.search

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.LiveTv
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import uniffi.tivi_core.SearchHit
import uniffi.tivi_core.SearchResults
import uniffi.tivi_core.SearchScope
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SearchScreen(
    uiState: SearchUiState,
    onAction: (SearchAction) -> Unit,
    onNavigateBack: () -> Unit,
    onPlayChannel: (SearchHit) -> Unit,
    onPlayCatchup: (SearchHit) -> Unit,
    onOpenMovie: (SearchHit) -> Unit,
    onOpenSeries: (SearchHit) -> Unit,
    modifier: Modifier = Modifier,
) {
    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { Text("Global Search") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back",
                        )
                    }
                },
                actions = {
                    uiState.results?.let { results ->
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            modifier = Modifier.padding(end = 12.dp),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Bolt,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp),
                                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                )
                                Text(
                                    text = "${results.elapsedMs} ms",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                )
                            }
                        }
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            OutlinedTextField(
                value = uiState.query,
                onValueChange = { onAction(SearchAction.UpdateQuery(it)) },
                placeholder = { Text("Search channels, EPG programs, movies, series...") },
                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                trailingIcon = {
                    if (uiState.query.isNotEmpty()) {
                        IconButton(onClick = { onAction(SearchAction.ClearQuery) }) {
                            Icon(Icons.Rounded.Close, contentDescription = "Clear search")
                        }
                    }
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(
                    onSearch = { onAction(SearchAction.Retry) },
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
            )

            ScopeFilterChipRow(
                selectedScope = uiState.scope,
                onSelectScope = { onAction(SearchAction.SelectScope(it)) },
            )

            AnimatedVisibility(visible = uiState.isSearching) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp),
                )
            }

            AnimatedVisibility(
                visible = uiState.errorBanner != null,
                enter = fadeIn(),
                exit = fadeOut(),
            ) {
                SearchErrorBanner(
                    message = uiState.errorBanner.orEmpty(),
                    onRetry = { onAction(SearchAction.Retry) },
                    onDismiss = { onAction(SearchAction.DismissError) },
                )
            }

            when {
                uiState.query.isBlank() -> {
                    SearchPromptState()
                }

                uiState.isSearching && uiState.results == null -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator()
                    }
                }

                uiState.isEmptyResult -> {
                    SearchNoResultsState(
                        query = uiState.query.trim(),
                        scope = uiState.scope,
                    )
                }

                uiState.results != null -> {
                    SearchResultsList(
                        results = uiState.results,
                        nowTs = uiState.nowTs,
                        onPlayChannel = onPlayChannel,
                        onPlayCatchup = onPlayCatchup,
                        onOpenMovie = onOpenMovie,
                        onOpenSeries = onOpenSeries,
                    )
                }
            }
        }
    }
}

@Composable
private fun ScopeFilterChipRow(
    selectedScope: SearchScope,
    onSelectScope: (SearchScope) -> Unit,
) {
    val scopes = remember {
        listOf(
            SearchScope.ALL to "All",
            SearchScope.LIVE to "Live",
            SearchScope.EPG to "EPG",
            SearchScope.MOVIE to "Movies",
            SearchScope.SERIES to "Series",
        )
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        scopes.forEach { (scope, label) ->
            FilterChip(
                selected = selectedScope == scope,
                onClick = { onSelectScope(scope) },
                label = { Text(label) },
            )
        }
    }
}

@Composable
private fun SearchErrorBanner(
    message: String,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
        ),
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.ErrorOutline,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onErrorContainer,
            )
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onRetry) {
                Text("Retry")
            }
            IconButton(onClick = onDismiss) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Dismiss error",
                    tint = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        }
    }
}

@Composable
private fun SearchPromptState() {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.size(56.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.Search,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(28.dp),
                    )
                }
            }
            Text(
                text = "Instant FTS5 Search",
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = "Search across Live channels, live & catch-up EPG schedules, Movies, and Series.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SearchNoResultsState(
    query: String,
    scope: SearchScope,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "No matches for \"$query\"",
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = if (scope == SearchScope.ALL) {
                    "Try a shorter prefix or another keyword."
                } else {
                    "Try switching the filter chip back to All."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SearchResultsList(
    results: SearchResults,
    nowTs: Long,
    onPlayChannel: (SearchHit) -> Unit,
    onPlayCatchup: (SearchHit) -> Unit,
    onOpenMovie: (SearchHit) -> Unit,
    onOpenSeries: (SearchHit) -> Unit,
) {
    val total = results.liveHits.size + results.epgHits.size + results.movieHits.size + results.seriesHits.size
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "metrics_header") {
            Text(
                text = "$total result${if (total == 1) "" else "s"} • ${results.elapsedMs} ms",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (results.liveHits.isNotEmpty()) {
            item(key = "header_live") {
                SearchGroupHeader(
                    title = "Live Channels",
                    count = results.liveHits.size,
                    icon = Icons.Rounded.LiveTv,
                )
            }
            items(
                items = results.liveHits,
                key = { "live_${it.id}" },
            ) { hit ->
                SearchHitCard(
                    hit = hit,
                    fallbackIcon = Icons.Rounded.LiveTv,
                    badgeText = "LIVE",
                    badgeIsHighlighted = true,
                    timeWindowText = null,
                    onClick = { onPlayChannel(hit) },
                )
            }
        }

        if (results.epgHits.isNotEmpty()) {
            item(key = "header_epg") {
                SearchGroupHeader(
                    title = "EPG Programs",
                    count = results.epgHits.size,
                    icon = Icons.Rounded.History,
                )
            }
            items(
                items = results.epgHits,
                key = { "epg_${it.id}_${it.startTs ?: 0L}" },
            ) { hit ->
                val timing = SearchHitClassifier.classifyEpgTiming(hit, nowTs)
                val badge = when (timing) {
                    EpgHitTiming.LIVE_NOW -> "LIVE NOW"
                    EpgHitTiming.CATCHUP -> "CATCH-UP"
                    EpgHitTiming.UPCOMING -> "UPCOMING"
                }
                val timeWindow = formatProgramRange(hit.startTs, hit.endTs)
                SearchHitCard(
                    hit = hit,
                    fallbackIcon = if (timing == EpgHitTiming.CATCHUP) Icons.Rounded.History else Icons.Rounded.Schedule,
                    badgeText = badge,
                    badgeIsHighlighted = timing != EpgHitTiming.UPCOMING,
                    timeWindowText = timeWindow,
                    onClick = {
                        when (timing) {
                            EpgHitTiming.CATCHUP -> onPlayCatchup(hit)
                            EpgHitTiming.LIVE_NOW, EpgHitTiming.UPCOMING -> onPlayChannel(hit)
                        }
                    },
                )
            }
        }

        if (results.movieHits.isNotEmpty()) {
            item(key = "header_movies") {
                SearchGroupHeader(
                    title = "Movies",
                    count = results.movieHits.size,
                    icon = Icons.Rounded.Movie,
                )
            }
            items(
                items = results.movieHits,
                key = { "movie_${it.id}" },
            ) { hit ->
                SearchHitCard(
                    hit = hit,
                    fallbackIcon = Icons.Rounded.Movie,
                    badgeText = "MOVIE",
                    badgeIsHighlighted = false,
                    timeWindowText = null,
                    onClick = { onOpenMovie(hit) },
                )
            }
        }

        if (results.seriesHits.isNotEmpty()) {
            item(key = "header_series") {
                SearchGroupHeader(
                    title = "Series",
                    count = results.seriesHits.size,
                    icon = Icons.Rounded.Tv,
                )
            }
            items(
                items = results.seriesHits,
                key = { "series_${it.id}" },
            ) { hit ->
                SearchHitCard(
                    hit = hit,
                    fallbackIcon = Icons.Rounded.Tv,
                    badgeText = "SERIES",
                    badgeIsHighlighted = false,
                    timeWindowText = null,
                    onClick = { onOpenSeries(hit) },
                )
            }
        }

        item(key = "bottom_spacer") {
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun SearchGroupHeader(
    title: String,
    count: Int,
    icon: ImageVector,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = "$title ($count)",
            style = MaterialTheme.typography.titleMedium,
        )
    }
}

@Composable
private fun SearchHitCard(
    hit: SearchHit,
    fallbackIcon: ImageVector,
    badgeText: String,
    badgeIsHighlighted: Boolean,
    timeWindowText: String?,
    onClick: () -> Unit,
) {
    ElevatedCard(
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.size(48.dp),
            ) {
                if (!hit.artworkUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = hit.artworkUrl,
                        contentDescription = hit.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                        Icon(
                            imageVector = fallbackIcon,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = hit.title,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = if (badgeIsHighlighted) {
                            MaterialTheme.colorScheme.tertiaryContainer
                        } else {
                            MaterialTheme.colorScheme.secondaryContainer
                        },
                    ) {
                        Text(
                            text = badgeText,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (badgeIsHighlighted) {
                                MaterialTheme.colorScheme.onTertiaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            },
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                        )
                    }
                }

                val subText = buildString {
                    hit.subtitle?.takeIf { it.isNotBlank() }?.let { append(it) }
                    if (!timeWindowText.isNullOrBlank()) {
                        if (isNotEmpty()) append(" • ")
                        append(timeWindowText)
                    }
                }
                if (subText.isNotEmpty()) {
                    Text(
                        text = subText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Spacer(Modifier.width(4.dp))
            Icon(
                imageVector = Icons.Rounded.PlayArrow,
                contentDescription = "Open",
                tint = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

private val SEARCH_TIME_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault())

private fun formatProgramRange(startTs: Long?, endTs: Long?): String? {
    if (startTs == null || endTs == null) return null
    return runCatching {
        val zone = ZoneId.systemDefault()
        val start = Instant.ofEpochSecond(startTs).atZone(zone).format(SEARCH_TIME_FORMATTER)
        val end = Instant.ofEpochSecond(endTs).atZone(zone).format(SEARCH_TIME_FORMATTER)
        "$start – $end"
    }.getOrNull()
}
