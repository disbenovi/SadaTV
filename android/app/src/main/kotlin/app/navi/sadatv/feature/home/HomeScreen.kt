package app.navi.sadatv.feature.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.LiveTv
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import uniffi.tivi_core.ChannelNowNext
import uniffi.tivi_core.ContinueWatchingItem
import uniffi.tivi_core.LiveChannel
import uniffi.tivi_core.RecentChannelItem
import uniffi.tivi_core.StreamKind
import uniffi.tivi_core.VodMovie
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    uiState: HomeUiState,
    onAction: (HomeAction) -> Unit,
    onOpenSearch: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenOnboarding: () -> Unit,
    onOpenLiveTv: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { Text("SadaTV") },
                actions = {
                    IconButton(
                        onClick = { onAction(HomeAction.Refresh) },
                        enabled = !uiState.isLoading && !uiState.isRefreshing,
                    ) {
                        if (uiState.isRefreshing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                            )
                        } else {
                            Icon(Icons.Rounded.Refresh, contentDescription = "Refresh dashboard")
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
            AnimatedVisibility(
                visible = uiState.errorBanner != null,
                enter = fadeIn(),
                exit = fadeOut(),
            ) {
                ErrorBannerCard(
                    message = uiState.errorBanner.orEmpty(),
                    onDismiss = { onAction(HomeAction.DismissError) },
                )
            }

            when {
                uiState.isLoading && uiState.isAllContentEmpty -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator()
                    }
                }

                uiState.isAllContentEmpty -> {
                    HomeEmptyState(
                        hasPlaylists = uiState.hasPlaylists,
                        onOpenOnboarding = onOpenOnboarding,
                        onOpenLiveTv = onOpenLiveTv,
                    )
                }

                else -> {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(top = 8.dp, bottom = 112.dp),
                        verticalArrangement = Arrangement.spacedBy(22.dp),
                    ) {
                        if (uiState.continueWatching.isNotEmpty()) {
                            item(key = "continue_watching_section") {
                                HomeRailSection(
                                    title = "Continue Watching",
                                    subtitle = "Pick up right where you left off",
                                ) {
                                    LazyRow(
                                        contentPadding = PaddingValues(horizontal = 16.dp),
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    ) {
                                        items(
                                            items = uiState.continueWatching,
                                            key = { "${it.kind.name}_${it.streamId}" },
                                        ) { item ->
                                            ContinueWatchingCard(
                                                item = item,
                                                onClick = { onAction(HomeAction.ResumeContinueWatching(item)) },
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        if (uiState.onNowHighlights.isNotEmpty()) {
                            item(key = "on_now_section") {
                                HomeRailSection(
                                    title = "On Now",
                                    subtitle = "Live broadcasts airing right now",
                                ) {
                                    val highlightChannels = uiState.onNowHighlights.map { it.channel }
                                    LazyRow(
                                        contentPadding = PaddingValues(horizontal = 16.dp),
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    ) {
                                        items(
                                            items = uiState.onNowHighlights,
                                            key = { "on_now_${it.channel.id}_${it.program.id}" },
                                        ) { highlight ->
                                            OnNowHighlightCard(
                                                highlight = highlight,
                                                nowTs = uiState.nowTs,
                                                onClick = {
                                                    onAction(
                                                        HomeAction.PlayChannel(
                                                            channel = highlight.channel,
                                                            sourceChannels = highlightChannels,
                                                        ),
                                                    )
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        if (uiState.favoriteChannels.isNotEmpty()) {
                            item(key = "favorites_section") {
                                HomeRailSection(
                                    title = "Pinned Favorites",
                                    subtitle = "1-tap live channels",
                                ) {
                                    LazyRow(
                                        contentPadding = PaddingValues(horizontal = 16.dp),
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    ) {
                                        items(
                                            items = uiState.favoriteChannels,
                                            key = { "fav_${it.id}" },
                                        ) { channel ->
                                            FavoriteChannelCard(
                                                channel = channel,
                                                nowNext = uiState.favoriteNowNextByChannelId[channel.id],
                                                onPlay = {
                                                    onAction(
                                                        HomeAction.PlayChannel(
                                                            channel = channel,
                                                            sourceChannels = uiState.favoriteChannels,
                                                        ),
                                                    )
                                                },
                                                onToggleFavorite = {
                                                    onAction(HomeAction.ToggleFavorite(channel))
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        if (uiState.recentChannels.isNotEmpty()) {
                            item(key = "recent_live_section") {
                                HomeRailSection(
                                    title = "Recent Live Channels",
                                    subtitle = "Jump back into your latest streams",
                                ) {
                                    val recentChannelList = uiState.recentChannels.map { it.channel }
                                    LazyRow(
                                        contentPadding = PaddingValues(horizontal = 16.dp),
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    ) {
                                        items(
                                            items = uiState.recentChannels,
                                            key = { "recent_${it.channel.id}" },
                                        ) { recent ->
                                            RecentChannelCard(
                                                recent = recent,
                                                nowTs = uiState.nowTs,
                                                onClick = {
                                                    onAction(
                                                        HomeAction.PlayChannel(
                                                            channel = recent.channel,
                                                            sourceChannels = recentChannelList,
                                                        ),
                                                    )
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        if (uiState.newlyAddedVod.isNotEmpty()) {
                            item(key = "newly_added_vod_section") {
                                HomeRailSection(
                                    title = "Newly Added Movies",
                                    subtitle = "Fresh on-demand arrivals",
                                ) {
                                    LazyRow(
                                        contentPadding = PaddingValues(horizontal = 16.dp),
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    ) {
                                        items(
                                            items = uiState.newlyAddedVod,
                                            key = { "vod_${it.id}" },
                                        ) { movie ->
                                            NewlyAddedVodCard(
                                                movie = movie,
                                                onClick = { onAction(HomeAction.OpenMovie(movie)) },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ErrorBannerCard(
    message: String,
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
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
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
private fun HomeEmptyState(
    hasPlaylists: Boolean,
    onOpenOnboarding: () -> Unit,
    onOpenLiveTv: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        ElevatedCard(
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.elevatedCardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            ),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.size(56.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.LiveTv,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(28.dp),
                        )
                    }
                }
                Text(
                    text = if (hasPlaylists) "Your Home Feed is Ready" else "Welcome to SadaTV",
                    style = MaterialTheme.typography.titleLarge,
                )
                Text(
                    text = if (hasPlaylists) {
                        "Watch a live channel, pin your favorites, or start a movie to see Continue Watching and On-Now highlights here."
                    } else {
                        "Connect an Xtream Codes, M3U, or Stalker playlist — or try 1-tap Demo HLS in seconds."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (hasPlaylists) {
                        Button(onClick = onOpenLiveTv) {
                            Icon(Icons.Rounded.LiveTv, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Browse Live TV")
                        }
                        FilledTonalButton(onClick = onOpenOnboarding) {
                            Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Add Source")
                        }
                    } else {
                        Button(onClick = onOpenOnboarding) {
                            Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Add Playlist / Demo HLS")
                        }
                        FilledTonalButton(onClick = onOpenLiveTv) {
                            Text("Explore Live TV")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeRailSection(
    title: String,
    subtitle: String,
    content: @Composable () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Column(modifier = Modifier.padding(horizontal = 16.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        content()
    }
}

@Composable
private fun ContinueWatchingCard(
    item: ContinueWatchingItem,
    onClick: () -> Unit,
) {
    val progress = HomeProgressMath.watchProgress(item.positionMs, item.durationMs)
    val remainingMin = ((item.durationMs - item.positionMs).coerceAtLeast(0L) / 60_000L)

    ElevatedCard(
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .width(220.dp)
            .clickable(onClick = onClick),
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(124.dp)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            ) {
                if (!item.artworkUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = item.artworkUrl,
                        contentDescription = item.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                        Icon(
                            imageVector = if (item.kind == StreamKind.EPISODE) Icons.Rounded.Tv else Icons.Rounded.Movie,
                            contentDescription = null,
                            modifier = Modifier.size(36.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.92f),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(8.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PlayArrow,
                            contentDescription = "Resume",
                            modifier = Modifier.size(14.dp),
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                        Text(
                            text = if (remainingMin > 0L) "${remainingMin}m left" else "Resume",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                }
            }

            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp),
            )

            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = item.subtitle?.takeIf { it.isNotBlank() }
                        ?: if (item.kind == StreamKind.EPISODE) "Episode" else "Movie",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun OnNowHighlightCard(
    highlight: OnNowHighlight,
    nowTs: Long,
    onClick: () -> Unit,
) {
    val progress = HomeProgressMath.programProgress(
        startTs = highlight.program.startTs,
        endTs = highlight.program.endTs,
        nowTs = nowTs,
    )
    ElevatedCard(
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .width(248.dp)
            .clickable(onClick = onClick),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ChannelLogoBox(
                    logoUrl = highlight.channel.logoUrl,
                    name = highlight.channel.name,
                    sizeDp = 40,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = highlight.channel.name,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = highlight.program.title,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                ) {
                    Text(
                        text = "ON NOW",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                    )
                }
            }
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp)),
            )
            Text(
                text = "${formatEpochHm(highlight.program.startTs)} – ${formatEpochHm(highlight.program.endTs)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun FavoriteChannelCard(
    channel: LiveChannel,
    nowNext: ChannelNowNext?,
    onPlay: () -> Unit,
    onToggleFavorite: () -> Unit,
) {
    ElevatedCard(
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .width(196.dp)
            .clickable(onClick = onPlay),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ChannelLogoBox(
                    logoUrl = channel.logoUrl,
                    name = channel.name,
                    sizeDp = 42,
                )
                Spacer(Modifier.weight(1f))
                IconButton(
                    onClick = onToggleFavorite,
                    modifier = Modifier.size(32.dp),
                ) {
                    Icon(
                        imageVector = if (channel.isFavorite) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                        contentDescription = if (channel.isFavorite) "Remove favorite" else "Add favorite",
                        tint = if (channel.isFavorite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            Text(
                text = channel.name,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = nowNext?.now?.title ?: channel.categoryName,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun RecentChannelCard(
    recent: RecentChannelItem,
    nowTs: Long,
    onClick: () -> Unit,
) {
    val nowProgram = recent.nowProgram
    ElevatedCard(
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .width(232.dp)
            .clickable(onClick = onClick),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ChannelLogoBox(
                    logoUrl = recent.channel.logoUrl,
                    name = recent.channel.name,
                    sizeDp = 42,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = recent.channel.name,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = nowProgram?.title ?: recent.channel.categoryName,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Icon(
                    imageVector = Icons.Rounded.History,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.size(18.dp),
                )
            }
            if (nowProgram != null) {
                LinearProgressIndicator(
                    progress = {
                        HomeProgressMath.programProgress(
                            startTs = nowProgram.startTs,
                            endTs = nowProgram.endTs,
                            nowTs = nowTs,
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(RoundedCornerShape(2.dp)),
                )
            }
        }
    }
}

@Composable
private fun NewlyAddedVodCard(
    movie: VodMovie,
    onClick: () -> Unit,
) {
    ElevatedCard(
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .width(142.dp)
            .clickable(onClick = onClick),
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(196.dp)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            ) {
                val art = movie.posterUrl ?: movie.backdropUrl
                if (!art.isNullOrBlank()) {
                    AsyncImage(
                        model = art,
                        contentDescription = movie.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                        Icon(
                            imageVector = Icons.Rounded.Movie,
                            contentDescription = null,
                            modifier = Modifier.size(34.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                movie.rating?.takeIf { it > 0.0 }?.let { rating ->
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.92f),
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(8.dp),
                    ) {
                        Text(
                            text = String.format(Locale.US, "%.1f", rating),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                        )
                    }
                }
            }

            if (movie.resumePositionMs > 0L && movie.durationMs > 0L && !movie.isWatched) {
                LinearProgressIndicator(
                    progress = { HomeProgressMath.watchProgress(movie.resumePositionMs, movie.durationMs) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp),
                )
            }

            Column(
                modifier = Modifier.padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = movie.title,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                val meta = listOfNotNull(
                    movie.year?.toString(),
                    movie.categoryName.takeIf { it.isNotBlank() },
                ).joinToString(" • ")
                if (meta.isNotEmpty()) {
                    Text(
                        text = meta,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun ChannelLogoBox(
    logoUrl: String?,
    name: String,
    sizeDp: Int,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.size(sizeDp.dp),
    ) {
        if (!logoUrl.isNullOrBlank()) {
            AsyncImage(
                model = logoUrl,
                contentDescription = name,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(4.dp),
            )
        } else {
            Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                Icon(
                    imageVector = Icons.Rounded.Tv,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size((sizeDp / 2).dp),
                )
            }
        }
    }
}

private val HOME_TIME_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault())

private fun formatEpochHm(epochSecs: Long): String {
    return runCatching {
        Instant.ofEpochSecond(epochSecs)
            .atZone(ZoneId.systemDefault())
            .format(HOME_TIME_FORMATTER)
    }.getOrDefault("--:--")
}
