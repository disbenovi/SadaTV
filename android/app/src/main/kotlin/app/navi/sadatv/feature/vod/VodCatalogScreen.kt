package app.navi.sadatv.feature.vod

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import kotlinx.coroutines.flow.distinctUntilChanged
import uniffi.tivi_core.VodMovie
import uniffi.tivi_core.VodSeries
import uniffi.tivi_core.VodSortOrder
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VodCatalogScreen(
    uiState: VodCatalogUiState,
    onAction: (VodCatalogAction) -> Unit,
    onOpenMovieDetail: (String) -> Unit,
    onOpenSeriesDetail: (String) -> Unit,
    onOpenSearch: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenOnboarding: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var sortMenuExpanded by remember { mutableStateOf(false) }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = if (uiState.mode == VodCatalogMode.MOVIES) "Movies" else "Series",
                    )
                },
                actions = {
                    Box {
                        IconButton(onClick = { sortMenuExpanded = true }) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.Sort,
                                contentDescription = "Sort order",
                            )
                        }
                        DropdownMenu(
                            expanded = sortMenuExpanded,
                            onDismissRequest = { sortMenuExpanded = false },
                        ) {
                            VodSortOrder.entries.forEach { order ->
                                DropdownMenuItem(
                                    text = { Text(sortOrderLabel(order)) },
                                    trailingIcon = {
                                        if (uiState.sortOrder == order) {
                                            Icon(
                                                imageVector = Icons.Rounded.Check,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary,
                                            )
                                        }
                                    },
                                    onClick = {
                                        sortMenuExpanded = false
                                        onAction(VodCatalogAction.SelectSortOrder(order))
                                    },
                                )
                            }
                        }
                    }
                    IconButton(onClick = onOpenSearch) {
                        Icon(Icons.Rounded.Search, contentDescription = "Search")
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Rounded.Settings, contentDescription = "Settings")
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
            if (uiState.playlists.size > 1 || uiState.selectedPlaylistId != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = uiState.selectedPlaylistId == null,
                        onClick = { onAction(VodCatalogAction.SelectPlaylist(null)) },
                        label = { Text("All Sources") },
                    )
                    uiState.playlists.forEach { playlist ->
                        FilterChip(
                            selected = uiState.selectedPlaylistId == playlist.id,
                            onClick = { onAction(VodCatalogAction.SelectPlaylist(playlist.id)) },
                            label = { Text(playlist.name) },
                        )
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilterChip(
                    selected = uiState.selectedCategoryId == null,
                    onClick = { onAction(VodCatalogAction.SelectCategory(null)) },
                    label = { Text("All") },
                )
                uiState.categories.forEach { category ->
                    FilterChip(
                        selected = uiState.selectedCategoryId == category.id,
                        onClick = { onAction(VodCatalogAction.SelectCategory(category.id)) },
                        label = { Text("${category.name} (${category.itemCount})") },
                    )
                }
            }

            AnimatedVisibility(visible = uiState.errorBanner != null) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = uiState.errorBanner.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { onAction(VodCatalogAction.DismissError) }) {
                            Text("Dismiss")
                        }
                    }
                }
            }

            when {
                uiState.isLoading && uiState.isEmpty -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator()
                    }
                }

                uiState.isEmpty -> {
                    VodCatalogEmptyState(
                        mode = uiState.mode,
                        hasPlaylists = uiState.playlists.isNotEmpty(),
                        hasActiveFilter = uiState.selectedCategoryId != null || uiState.selectedPlaylistId != null,
                        onResetFilters = {
                            onAction(VodCatalogAction.SelectPlaylist(null))
                            onAction(VodCatalogAction.SelectCategory(null))
                        },
                        onOpenOnboarding = onOpenOnboarding,
                    )
                }

                else -> {
                    VodPosterGrid(
                        uiState = uiState,
                        onLoadMore = { onAction(VodCatalogAction.LoadMore) },
                        onOpenMovieDetail = onOpenMovieDetail,
                        onOpenSeriesDetail = onOpenSeriesDetail,
                    )
                }
            }
        }
    }
}

@Composable
private fun VodPosterGrid(
    uiState: VodCatalogUiState,
    onLoadMore: () -> Unit,
    onOpenMovieDetail: (String) -> Unit,
    onOpenSeriesDetail: (String) -> Unit,
) {
    val gridState = rememberLazyGridState()
    val itemCount = if (uiState.mode == VodCatalogMode.MOVIES) {
        uiState.movies.size
    } else {
        uiState.series.size
    }

    LaunchedEffect(gridState, itemCount, uiState.hasMore) {
        snapshotFlow {
            gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
        }
            .distinctUntilChanged()
            .collect { lastVisibleIndex ->
                if (uiState.hasMore && lastVisibleIndex >= (itemCount - 12).coerceAtLeast(0)) {
                    onLoadMore()
                }
            }
    }

    LazyVerticalGrid(
        state = gridState,
        columns = GridCells.Adaptive(minSize = 128.dp),
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = 8.dp,
            bottom = 112.dp,
        ),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        if (uiState.mode == VodCatalogMode.MOVIES) {
            items(
                items = uiState.movies,
                key = { it.id },
            ) { movie ->
                VodMoviePosterCard(
                    movie = movie,
                    onClick = { onOpenMovieDetail(movie.id) },
                )
            }
        } else {
            items(
                items = uiState.series,
                key = { it.id },
            ) { series ->
                VodSeriesPosterCard(
                    series = series,
                    onClick = { onOpenSeriesDetail(series.id) },
                )
            }
        }

        if (uiState.isLoadingMore) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(28.dp),
                        strokeWidth = 2.5.dp,
                    )
                }
            }
        }
    }
}

@Composable
private fun VodMoviePosterCard(
    movie: VodMovie,
    onClick: () -> Unit,
) {
    val resumeProgress = VodProgressMath.resumeFraction(
        resumePositionMs = movie.resumePositionMs,
        durationMs = movie.durationMs,
        durationSecs = movie.durationSecs,
    )
    val showResumeBar = !movie.isWatched && resumeProgress > 0f

    PosterCardFrame(
        title = movie.title,
        posterUrl = movie.posterUrl,
        year = movie.year,
        rating = movie.rating,
        isWatched = movie.isWatched,
        isDownloaded = movie.isDownloaded,
        resumeProgress = if (showResumeBar) resumeProgress else 0f,
        isSeries = false,
        onClick = onClick,
    )
}

@Composable
private fun VodSeriesPosterCard(
    series: VodSeries,
    onClick: () -> Unit,
) {
    PosterCardFrame(
        title = series.title,
        posterUrl = series.posterUrl,
        year = series.year,
        rating = series.rating,
        isWatched = false,
        isDownloaded = false,
        resumeProgress = 0f,
        isSeries = true,
        onClick = onClick,
    )
}

@Composable
private fun PosterCardFrame(
    title: String,
    posterUrl: String?,
    year: Int?,
    rating: Double?,
    isWatched: Boolean,
    isDownloaded: Boolean,
    resumeProgress: Float,
    isSeries: Boolean,
    onClick: () -> Unit,
) {
    ElevatedCard(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(2f / 3f)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            ) {
                if (!posterUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = posterUrl,
                        contentDescription = title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = if (isSeries) Icons.Rounded.Tv else Icons.Rounded.Movie,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                            modifier = Modifier.size(38.dp),
                        )
                    }
                }

                // Top badges: Rating on start, Downloaded/Watched on end
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .padding(6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (rating != null && rating > 0.0) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = Color.Black.copy(alpha = 0.72f),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Star,
                                    contentDescription = null,
                                    tint = Color(0xFFFFD54F),
                                    modifier = Modifier.size(12.dp),
                                )
                                Text(
                                    text = String.format(Locale.US, "%.1f", rating),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color.White,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    } else {
                        Spacer(Modifier.width(1.dp))
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (isDownloaded) {
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.92f),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.DownloadDone,
                                    contentDescription = "Downloaded offline",
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier
                                        .padding(4.dp)
                                        .size(14.dp),
                                )
                            }
                        }
                        if (isWatched) {
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.92f),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.CheckCircle,
                                    contentDescription = "Watched",
                                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier
                                        .padding(4.dp)
                                        .size(14.dp),
                                )
                            }
                        }
                    }
                }

                // Bottom scrim + exact resume progress bar overlay
                if (resumeProgress > 0f) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(28.dp)
                            .align(Alignment.BottomCenter)
                            .background(
                                Brush.verticalGradient(
                                    listOf(Color.Transparent, Color.Black.copy(alpha = 0.75f)),
                                ),
                            ),
                    )
                    LinearProgressIndicator(
                        progress = { resumeProgress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .align(Alignment.BottomCenter)
                            .clip(RoundedCornerShape(bottomStart = 0.dp, bottomEnd = 0.dp)),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = Color.White.copy(alpha = 0.28f),
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    minLines = 2,
                )
                if (year != null && year > 0) {
                    Text(
                        text = year.toString(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun VodCatalogEmptyState(
    mode: VodCatalogMode,
    hasPlaylists: Boolean,
    hasActiveFilter: Boolean,
    onResetFilters: () -> Unit,
    onOpenOnboarding: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = if (mode == VodCatalogMode.MOVIES) Icons.Rounded.Movie else Icons.Rounded.Tv,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(48.dp),
            )
            Text(
                text = if (mode == VodCatalogMode.MOVIES) "No Movies Found" else "No Series Found",
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = when {
                    hasActiveFilter -> "No items match the selected source or category filter."
                    hasPlaylists -> "Your configured sources do not contain on-demand titles in this section yet."
                    else -> "Add an Xtream or M3U source with on-demand Movies & Series to browse your catalog."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (hasActiveFilter) {
                FilledTonalButton(onClick = onResetFilters) {
                    Text("Show All")
                }
            } else if (!hasPlaylists) {
                FilledTonalButton(onClick = onOpenOnboarding) {
                    Text("Add Playlist / Source")
                }
            }
        }
    }
}

private fun sortOrderLabel(order: VodSortOrder): String = when (order) {
    VodSortOrder.DEFAULT -> "Default Order"
    VodSortOrder.TITLE_ASC -> "Title (A–Z)"
    VodSortOrder.TITLE_DESC -> "Title (Z–A)"
    VodSortOrder.ADDED_DESC -> "Recently Added"
    VodSortOrder.RATING_DESC -> "Highest Rated"
    VodSortOrder.YEAR_DESC -> "Newest Year"
}
