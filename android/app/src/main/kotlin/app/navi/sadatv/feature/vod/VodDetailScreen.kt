package app.navi.sadatv.feature.vod

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoMode
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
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
import uniffi.tivi_core.StreamKind
import uniffi.tivi_core.VodEpisode
import uniffi.tivi_core.VodMovie
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VodDetailScreen(
    uiState: VodDetailUiState,
    onAction: (VodDetailAction) -> Unit,
    onPlayMovie: (String) -> Unit,
    onPlayEpisode: (String) -> Unit,
    onDownloadMovie: (VodMovie) -> Unit,
    onDownloadEpisode: (VodEpisode) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onDownloadSeason: ((List<VodEpisode>) -> Unit)? = null,
) {
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(uiState.statusMessage) {
        val msg = uiState.statusMessage
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            onAction(VodDetailAction.DismissStatusMessage)
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = innerPadding.calculateBottomPadding()),
        ) {
            when {
                uiState.isLoading && uiState.movieDetail == null && uiState.series == null -> {
                    Box(modifier = Modifier.fillMaxSize()) {
                        DetailTopControls(
                            isFavorite = uiState.isFavorite,
                            showFavorite = false,
                            onBack = onBack,
                            onToggleFavorite = {},
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .statusBarsPadding(),
                        )
                        CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                    }
                }

                uiState.itemKind == StreamKind.SERIES && uiState.series != null -> {
                    SeriesDetailContent(
                        uiState = uiState,
                        onAction = onAction,
                        onPlayEpisode = onPlayEpisode,
                        onDownloadEpisode = onDownloadEpisode,
                        onDownloadSeason = { episodes ->
                            if (onDownloadSeason != null) {
                                onDownloadSeason(episodes)
                            } else {
                                episodes.filter { !it.isDownloaded }.forEach(onDownloadEpisode)
                            }
                        },
                        onBack = onBack,
                    )
                }

                uiState.movieDetail != null -> {
                    MovieDetailContent(
                        movieDetail = uiState.movieDetail,
                        errorBanner = uiState.errorBanner,
                        onDismissError = { onAction(VodDetailAction.DismissError) },
                        onToggleFavorite = { onAction(VodDetailAction.ToggleFavorite) },
                        onPlayMovie = { onPlayMovie(uiState.movieDetail.movie.id) },
                        onDownloadMovie = { onDownloadMovie(uiState.movieDetail.movie) },
                        onBack = onBack,
                    )
                }

                else -> {
                    Column(modifier = Modifier.fillMaxSize()) {
                        DetailTopControls(
                            isFavorite = false,
                            showFavorite = false,
                            onBack = onBack,
                            onToggleFavorite = {},
                            modifier = Modifier.statusBarsPadding(),
                        )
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
                                Text(
                                    text = uiState.errorBanner ?: "Title details unavailable.",
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                FilledTonalButton(onClick = { onAction(VodDetailAction.Refresh) }) {
                                    Text("Retry")
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (uiState.autoDownloadRule.isSheetOpen && uiState.series != null) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { onAction(VodDetailAction.CloseAutoDownloadSheet) },
            sheetState = sheetState,
        ) {
            SeriesAutoDownloadRuleSheetContent(
                seriesTitle = uiState.series.title,
                ruleState = uiState.autoDownloadRule,
                onAction = onAction,
            )
        }
    }
}

@Composable
private fun MovieDetailContent(
    movieDetail: VodMovieDetailUi,
    errorBanner: String?,
    onDismissError: () -> Unit,
    onToggleFavorite: () -> Unit,
    onPlayMovie: () -> Unit,
    onDownloadMovie: () -> Unit,
    onBack: () -> Unit,
) {
    val movie = movieDetail.movie
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 36.dp),
    ) {
        item {
            VodHeroHeader(
                title = movie.title,
                categoryName = movie.categoryName,
                posterUrl = movie.posterUrl,
                backdropUrl = movie.backdropUrl ?: movie.posterUrl,
                year = movie.year,
                rating = movie.rating,
                durationLabel = movieDetail.durationLabel,
                genre = movie.genre,
                isFavorite = movieDetail.isFavorite,
                isSeries = false,
                isWatched = movieDetail.isWatched,
                isDownloaded = movieDetail.isDownloaded,
                onBack = onBack,
                onToggleFavorite = onToggleFavorite,
            )
        }

        if (!errorBanner.isNullOrBlank()) {
            item {
                SanitizedErrorBanner(
                    message = errorBanner,
                    onDismiss = onDismissError,
                )
            }
        }

        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (movieDetail.hasResume && movieDetail.resumeProgress > 0f) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        LinearProgressIndicator(
                            progress = { movieDetail.resumeProgress },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp)),
                        )
                        movieDetail.remainingLabel?.let { rem ->
                            Text(
                                text = rem,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Button(
                        onClick = onPlayMovie,
                        modifier = Modifier
                            .weight(1f)
                            .height(50.dp),
                    ) {
                        Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        val playLabel = when {
                            movieDetail.hasResume && movieDetail.remainingLabel != null ->
                                "Resume • ${movieDetail.remainingLabel}"
                            movieDetail.hasResume -> "Resume"
                            movieDetail.isWatched -> "Watch Again"
                            else -> "Play Movie"
                        }
                        Text(
                            text = playLabel,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    FilledTonalButton(
                        onClick = onDownloadMovie,
                        modifier = Modifier.height(50.dp),
                    ) {
                        Icon(
                            imageVector = if (movieDetail.isDownloaded) {
                                Icons.Rounded.DownloadDone
                            } else {
                                Icons.Rounded.Download
                            },
                            contentDescription = null,
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(if (movieDetail.isDownloaded) "Offline" else "Download")
                    }
                }

                PlotAndCastSection(
                    plot = movie.plot,
                    cast = movie.cast,
                )
            }
        }
    }
}

@Composable
private fun SeriesDetailContent(
    uiState: VodDetailUiState,
    onAction: (VodDetailAction) -> Unit,
    onPlayEpisode: (String) -> Unit,
    onDownloadEpisode: (VodEpisode) -> Unit,
    onDownloadSeason: (List<VodEpisode>) -> Unit,
    onBack: () -> Unit,
) {
    val series = uiState.series ?: return
    val nextEp = uiState.nextPlayableEpisode

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 36.dp),
    ) {
        item {
            VodHeroHeader(
                title = series.title,
                categoryName = series.categoryName,
                posterUrl = series.posterUrl,
                backdropUrl = series.backdropUrl ?: series.posterUrl,
                year = series.year,
                rating = series.rating,
                durationLabel = if (uiState.seasons.isNotEmpty()) {
                    "${uiState.seasons.size} ${if (uiState.seasons.size == 1) "Season" else "Seasons"}"
                } else {
                    null
                },
                genre = series.genre,
                isFavorite = uiState.isFavorite,
                isSeries = true,
                isWatched = false,
                isDownloaded = uiState.allEpisodes.any { it.isDownloaded },
                onBack = onBack,
                onToggleFavorite = { onAction(VodDetailAction.ToggleFavorite) },
            )
        }

        if (!uiState.errorBanner.isNullOrBlank()) {
            item {
                SanitizedErrorBanner(
                    message = uiState.errorBanner,
                    onDismiss = { onAction(VodDetailAction.DismissError) },
                )
            }
        }

        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (nextEp != null) {
                    val epCode = formatEpisodeCode(nextEp.episode.seasonNumber, nextEp.episode.episodeNumber)
                    Button(
                        onClick = { onPlayEpisode(nextEp.episode.id) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp),
                    ) {
                        Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        val label = when {
                            nextEp.hasResume && nextEp.remainingLabel != null ->
                                "Resume $epCode • ${nextEp.remainingLabel}"
                            nextEp.hasResume -> "Resume $epCode"
                            else -> "Play $epCode • ${nextEp.episode.title}"
                        }
                        Text(
                            text = label,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                // Series Auto-Download rule summary card
                SeriesAutoDownloadSummaryCard(
                    ruleState = uiState.autoDownloadRule,
                    onConfigure = { onAction(VodDetailAction.OpenAutoDownloadSheet) },
                )

                PlotAndCastSection(
                    plot = series.plot,
                    cast = series.cast,
                )
            }
        }

        if (uiState.seasons.isNotEmpty()) {
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "Episodes",
                        style = MaterialTheme.typography.titleLarge,
                    )
                    val pendingSeasonDownloads = uiState.visibleEpisodes
                        .map { it.episode }
                        .filter { !it.isDownloaded }
                    if (uiState.visibleEpisodes.isNotEmpty()) {
                        OutlinedButton(
                            onClick = { onDownloadSeason(uiState.visibleEpisodes.map { it.episode }) },
                            enabled = pendingSeasonDownloads.isNotEmpty(),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Icon(
                                imageVector = if (pendingSeasonDownloads.isEmpty()) {
                                    Icons.Rounded.DownloadDone
                                } else {
                                    Icons.Rounded.Download
                                },
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = if (pendingSeasonDownloads.isEmpty()) {
                                    "Season Offline"
                                } else {
                                    "Download Season"
                                },
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }
                    }
                }
            }

            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    uiState.seasons.forEach { season ->
                        FilterChip(
                            selected = uiState.selectedSeason == season,
                            onClick = { onAction(VodDetailAction.SelectSeason(season)) },
                            label = {
                                Text(if (season == 0) "Specials" else "Season $season")
                            },
                        )
                    }
                }
            }
        }

        if (uiState.visibleEpisodes.isEmpty()) {
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "No episodes available for this series.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            items(
                items = uiState.visibleEpisodes,
                key = { it.episode.id },
            ) { item ->
                VodEpisodeRowCard(
                    item = item,
                    onPlay = { onPlayEpisode(item.episode.id) },
                    onDownload = { onDownloadEpisode(item.episode) },
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VodHeroHeader(
    title: String,
    categoryName: String,
    posterUrl: String?,
    backdropUrl: String?,
    year: Int?,
    rating: Double?,
    durationLabel: String?,
    genre: String?,
    isFavorite: Boolean,
    isSeries: Boolean,
    isWatched: Boolean,
    isDownloaded: Boolean,
    onBack: () -> Unit,
    onToggleFavorite: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(250.dp)
                .background(MaterialTheme.colorScheme.surfaceContainerHighest),
        ) {
            if (!backdropUrl.isNullOrBlank()) {
                AsyncImage(
                    model = backdropUrl,
                    contentDescription = title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                Color.Black.copy(alpha = 0.45f),
                                Color.Black.copy(alpha = 0.15f),
                                MaterialTheme.colorScheme.background,
                            ),
                        ),
                    ),
            )

            DetailTopControls(
                isFavorite = isFavorite,
                showFavorite = true,
                onBack = onBack,
                onToggleFavorite = onToggleFavorite,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding(),
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            Surface(
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 4.dp,
                shadowElevation = 6.dp,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier
                    .width(108.dp)
                    .aspectRatio(2f / 3f),
            ) {
                if (!posterUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = posterUrl,
                        contentDescription = title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                        Icon(
                            imageVector = if (isSeries) Icons.Rounded.Tv else Icons.Rounded.Movie,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(36.dp),
                        )
                    }
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.headlineSmall,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                if (categoryName.isNotBlank()) {
                    Text(
                        text = categoryName,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }

        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (year != null && year > 0) {
                AssistChip(
                    onClick = {},
                    label = { Text(year.toString()) },
                )
            }
            if (rating != null && rating > 0.0) {
                AssistChip(
                    onClick = {},
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Rounded.Star,
                            contentDescription = null,
                            tint = Color(0xFFFFC107),
                            modifier = Modifier.size(16.dp),
                        )
                    },
                    label = { Text(String.format(Locale.US, "%.1f", rating)) },
                )
            }
            if (!durationLabel.isNullOrBlank()) {
                AssistChip(
                    onClick = {},
                    label = { Text(durationLabel) },
                )
            }
            if (isWatched) {
                AssistChip(
                    onClick = {},
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                    label = { Text("Watched") },
                )
            }
            if (isDownloaded) {
                AssistChip(
                    onClick = {},
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Rounded.DownloadDone,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                    label = { Text("Downloaded") },
                )
            }
            genre?.split(",", "/", "|")
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.take(3)
                ?.forEach { tag ->
                    AssistChip(
                        onClick = {},
                        label = { Text(tag) },
                    )
                }
        }
    }
}

@Composable
private fun DetailTopControls(
    isFavorite: Boolean,
    showFavorite: Boolean,
    onBack: () -> Unit,
    onToggleFavorite: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FilledTonalIconButton(
            onClick = onBack,
            colors = IconButtonDefaults.filledTonalIconButtonColors(
                containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.78f),
            ),
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                contentDescription = "Back",
            )
        }

        if (showFavorite) {
            FilledTonalIconButton(
                onClick = onToggleFavorite,
                colors = IconButtonDefaults.filledTonalIconButtonColors(
                    containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.78f),
                ),
            ) {
                Icon(
                    imageVector = if (isFavorite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                    contentDescription = if (isFavorite) "Remove from favorites" else "Add to favorites",
                    tint = if (isFavorite) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

@Composable
private fun PlotAndCastSection(
    plot: String?,
    cast: String?,
) {
    if (!plot.isNullOrBlank()) {
        Text(
            text = plot.trim(),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (!cast.isNullOrBlank()) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = "Cast",
                style = MaterialTheme.typography.labelLarge,
            )
            Text(
                text = cast.trim(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SeriesAutoDownloadSummaryCard(
    ruleState: SeriesAutoDownloadRuleState,
    onConfigure: () -> Unit,
) {
    ElevatedCard(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onConfigure),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Surface(
                shape = CircleShape,
                color = if (ruleState.enabled) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHighest
                },
            ) {
                Icon(
                    imageVector = Icons.Rounded.AutoMode,
                    contentDescription = null,
                    tint = if (ruleState.enabled) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier
                        .padding(10.dp)
                        .size(20.dp),
                )
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = "Series Auto-Download",
                    style = MaterialTheme.typography.titleSmall,
                )
                val summary = if (ruleState.enabled) {
                    buildString {
                        append("Keep ${ruleState.keepUnwatchedCount} unwatched")
                        if (ruleState.deleteWatched) append(" • Delete watched")
                        if (ruleState.wifiOnly) append(" • Wi-Fi only")
                    }
                } else {
                    "Off — tap to keep next episodes offline automatically"
                }
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            TextButton(onClick = onConfigure) {
                Text(if (ruleState.enabled) "Edit" else "Set Up")
            }
        }
    }
}

@Composable
private fun SeriesAutoDownloadRuleSheetContent(
    seriesTitle: String,
    ruleState: SeriesAutoDownloadRuleState,
    onAction: (VodDetailAction) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 24.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = "Series Auto-Download",
                style = MaterialTheme.typography.titleLarge,
            )
            Text(
                text = seriesTitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Enable Auto-Download", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Automatically queue upcoming unwatched episodes",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = ruleState.enabled,
                onCheckedChange = { onAction(VodDetailAction.SetRuleEnabled(it)) },
            )
        }

        HorizontalDivider()

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Keep Unwatched Episodes", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Maintain up to ${ruleState.keepUnwatchedCount} episodes ahead",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledIconButton(
                    onClick = {
                        onAction(VodDetailAction.SetRuleKeepUnwatchedCount(ruleState.keepUnwatchedCount - 1))
                    },
                    enabled = ruleState.keepUnwatchedCount > 1,
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(Icons.Rounded.Remove, contentDescription = "Decrease", modifier = Modifier.size(18.dp))
                }
                Text(
                    text = ruleState.keepUnwatchedCount.toString(),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                FilledIconButton(
                    onClick = {
                        onAction(VodDetailAction.SetRuleKeepUnwatchedCount(ruleState.keepUnwatchedCount + 1))
                    },
                    enabled = ruleState.keepUnwatchedCount < VodDetailViewModel.MAX_KEEP_UNWATCHED,
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = "Increase", modifier = Modifier.size(18.dp))
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Delete Watched Episodes", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Remove offline files once marked watched (>=95%)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = ruleState.deleteWatched,
                onCheckedChange = { onAction(VodDetailAction.SetRuleDeleteWatched(it)) },
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Wi-Fi Only", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Pause automatic episode sync on metered connections",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = ruleState.wifiOnly,
                onCheckedChange = { onAction(VodDetailAction.SetRuleWifiOnly(it)) },
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp, bottom = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedButton(
                onClick = { onAction(VodDetailAction.CloseAutoDownloadSheet) },
                modifier = Modifier.weight(1f),
            ) {
                Text("Cancel")
            }
            Button(
                onClick = { onAction(VodDetailAction.SaveAutoDownloadRule) },
                enabled = !ruleState.isSaving,
                modifier = Modifier.weight(1f),
            ) {
                if (ruleState.isSaving) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                    )
                } else {
                    Text("Save Rule")
                }
            }
        }
    }
}

@Composable
private fun VodEpisodeRowCard(
    item: VodEpisodeUiItem,
    onPlay: () -> Unit,
    onDownload: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ep = item.episode
    ElevatedCard(
        shape = MaterialTheme.shapes.medium,
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onPlay),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .width(116.dp)
                        .aspectRatio(16f / 9f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                ) {
                    if (!ep.stillUrl.isNullOrBlank()) {
                        AsyncImage(
                            model = ep.stillUrl,
                            contentDescription = ep.title,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.PlayArrow,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    if (item.resumeProgress > 0f && !item.isWatched) {
                        LinearProgressIndicator(
                            progress = { item.resumeProgress },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(4.dp)
                                .align(Alignment.BottomCenter),
                            color = MaterialTheme.colorScheme.primary,
                            trackColor = Color.Black.copy(alpha = 0.45f),
                        )
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = formatEpisodeCode(ep.seasonNumber, ep.episodeNumber),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold,
                        )
                        item.durationLabel?.let { dur ->
                            Text(
                                text = "• $dur",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (item.isWatched) {
                            Icon(
                                imageVector = Icons.Rounded.CheckCircle,
                                contentDescription = "Watched",
                                tint = MaterialTheme.colorScheme.secondary,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                        if (item.isDownloaded) {
                            Icon(
                                imageVector = Icons.Rounded.DownloadDone,
                                contentDescription = "Downloaded offline",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }

                    Text(
                        text = ep.title,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )

                    if (item.hasResume && item.remainingLabel != null) {
                        Text(
                            text = item.remainingLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    } else if (!ep.plot.isNullOrBlank()) {
                        Text(
                            text = ep.plot.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                IconButton(onClick = onDownload) {
                    Icon(
                        imageVector = if (item.isDownloaded) {
                            Icons.Rounded.DownloadDone
                        } else {
                            Icons.Rounded.Download
                        },
                        contentDescription = if (item.isDownloaded) {
                            "Episode downloaded"
                        } else {
                            "Download episode"
                        },
                        tint = if (item.isDownloaded) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun SanitizedErrorBanner(
    message: String,
    onDismiss: () -> Unit,
) {
    AnimatedVisibility(visible = message.isNotBlank()) {
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 4.dp),
        ) {
            Row(
                modifier = Modifier.padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onDismiss) {
                    Text("Dismiss")
                }
            }
        }
    }
}

private fun formatEpisodeCode(seasonNumber: Int, episodeNumber: Int): String =
    String.format(Locale.US, "S%02dE%02d", seasonNumber, episodeNumber)
