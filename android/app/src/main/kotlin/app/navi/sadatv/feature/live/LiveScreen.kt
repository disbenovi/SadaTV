package app.navi.sadatv.feature.live

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.rounded.AutoAwesomeMotion
import androidx.compose.material.icons.rounded.CalendarViewDay
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FiberManualRecord
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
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
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import kotlinx.coroutines.flow.distinctUntilChanged
import uniffi.tivi_core.CatchupMode
import uniffi.tivi_core.ChannelNowNext
import uniffi.tivi_core.LiveChannel
import uniffi.tivi_core.VirtualChannel
import uniffi.tivi_core.VirtualNowPlaying

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LiveScreen(
    uiState: LiveUiState,
    onAction: (LiveAction) -> Unit,
    onOpenSearch: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenMultiView: () -> Unit,
    onOpenOnboarding: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { Text("Live TV") },
                actions = {
                    IconButton(onClick = { onAction(LiveAction.OpenVirtualChannelSheet) }) {
                        Icon(
                            imageVector = Icons.Rounded.AutoAwesomeMotion,
                            contentDescription = "Virtual 24/7 Channels",
                        )
                    }
                    IconButton(onClick = onOpenMultiView) {
                        Icon(
                            imageVector = Icons.Rounded.GridView,
                            contentDescription = "Multi-View",
                        )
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
            // View Mode toggle + inline filter search
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SingleChoiceSegmentedButtonRow(modifier = Modifier.weight(1f)) {
                    SegmentedButton(
                        selected = uiState.viewMode == LiveViewMode.LIST,
                        onClick = { onAction(LiveAction.SetViewMode(LiveViewMode.LIST)) },
                        shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                        icon = { Icon(Icons.AutoMirrored.Rounded.List, contentDescription = null, modifier = Modifier.size(16.dp)) },
                        label = { Text("Channels") },
                    )
                    SegmentedButton(
                        selected = uiState.viewMode == LiveViewMode.EPG_GUIDE,
                        onClick = { onAction(LiveAction.SetViewMode(LiveViewMode.EPG_GUIDE)) },
                        shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                        icon = { Icon(Icons.Rounded.CalendarViewDay, contentDescription = null, modifier = Modifier.size(16.dp)) },
                        label = { Text("2D Guide") },
                    )
                }
            }

            OutlinedTextField(
                value = uiState.searchQuery,
                onValueChange = { onAction(LiveAction.UpdateSearchQuery(it)) },
                placeholder = { Text("Filter channels...") },
                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                trailingIcon = {
                    if (uiState.searchQuery.isNotEmpty()) {
                        IconButton(onClick = { onAction(LiveAction.UpdateSearchQuery("")) }) {
                            Icon(Icons.Rounded.Close, contentDescription = "Clear")
                        }
                    }
                },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
            )

            // Category & Custom Group Filter Chips
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = uiState.selectedFilter is LiveFilter.All,
                    onClick = { onAction(LiveAction.SelectFilter(LiveFilter.All)) },
                    label = { Text("All") },
                )
                FilterChip(
                    selected = uiState.selectedFilter is LiveFilter.Favorites,
                    onClick = { onAction(LiveAction.SelectFilter(LiveFilter.Favorites)) },
                    leadingIcon = { Icon(Icons.Rounded.Star, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    label = { Text("Favorites") },
                )
                FilterChip(
                    selected = uiState.selectedFilter is LiveFilter.VirtualChannels,
                    onClick = { onAction(LiveAction.SelectFilter(LiveFilter.VirtualChannels)) },
                    leadingIcon = { Icon(Icons.Rounded.AutoAwesomeMotion, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    label = { Text("24/7 (${uiState.virtualChannels.size})") },
                )
                uiState.customGroups.forEach { group ->
                    FilterChip(
                        selected = (uiState.selectedFilter as? LiveFilter.CustomGroup)?.groupId == group.id,
                        onClick = {
                            onAction(LiveAction.SelectFilter(LiveFilter.CustomGroup(group.id, group.name)))
                        },
                        label = { Text("${group.name} (${group.channelCount})") },
                    )
                }
                uiState.categories.forEach { category ->
                    FilterChip(
                        selected = (uiState.selectedFilter as? LiveFilter.Category)?.categoryId == category.id,
                        onClick = {
                            onAction(LiveAction.SelectFilter(LiveFilter.Category(category.id, category.name)))
                        },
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
                        TextButton(onClick = { onAction(LiveAction.DismissError) }) {
                            Text("Dismiss")
                        }
                    }
                }
            }

            when {
                uiState.isLoading && uiState.channels.isEmpty() -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }

                uiState.selectedFilter is LiveFilter.VirtualChannels -> {
                    VirtualChannelListContent(
                        virtualChannels = uiState.virtualChannels,
                        nowPlayingMap = uiState.virtualNowPlaying,
                        onPlay = { onAction(LiveAction.PlayVirtualChannel(it)) },
                        onOpenBuilder = { onAction(LiveAction.OpenVirtualChannelSheet) },
                    )
                }

                uiState.channels.isEmpty() -> {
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
                            Text(
                                text = "No Live Channels",
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = "Add an Xtream, M3U, Stalker, or 1-tap Demo HLS source to start watching.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            TextButton(onClick = onOpenOnboarding) {
                                Text("Add Playlist / Demo HLS")
                            }
                        }
                    }
                }

                uiState.viewMode == LiveViewMode.EPG_GUIDE -> {
                    EpgTimelineGrid(
                        channels = uiState.channels,
                        programsByChannelId = uiState.epgProgramsByChannelId,
                        windowStartTs = uiState.epgWindowStartTs,
                        windowEndTs = uiState.epgWindowEndTs,
                        nowTs = uiState.epgNowTs,
                        hasMoreChannels = uiState.hasMoreChannels,
                        onVisibleRangeChanged = { first, last ->
                            onAction(LiveAction.EpgVisibleRangeChanged(first, last))
                        },
                        onLoadMoreChannels = { onAction(LiveAction.LoadMoreChannels) },
                        onShiftWindow = { delta -> onAction(LiveAction.ShiftEpgWindow(delta)) },
                        onJumpToNow = { onAction(LiveAction.JumpEpgToNow) },
                        onPlayChannel = { ch -> onAction(LiveAction.PlayChannel(ch)) },
                        onPlayCatchup = { ch, prog -> onAction(LiveAction.PlayCatchup(ch, prog)) },
                        onRequestRecord = { ch, prog -> onAction(LiveAction.RequestDvrRecord(ch, prog)) },
                    )
                }

                else -> {
                    ChannelListContent(
                        channels = uiState.channels,
                        nowNextByChannelId = uiState.nowNextByChannelId,
                        nowTs = uiState.epgNowTs,
                        hasMoreChannels = uiState.hasMoreChannels,
                        isLoadingMore = uiState.isLoadingMore,
                        onLoadMore = { onAction(LiveAction.LoadMoreChannels) },
                        onPlayChannel = { onAction(LiveAction.PlayChannel(it)) },
                        onToggleFavorite = { onAction(LiveAction.ToggleFavorite(it)) },
                        onAddToMultiView = { onAction(LiveAction.AddToMultiView(it)) },
                        onRecordChannel = { onAction(LiveAction.RequestDvrRecord(it, null)) },
                    )
                }
            }
        }
    }

    if (uiState.isVirtualSheetOpen) {
        VirtualChannelSheet(
            virtualChannels = uiState.virtualChannels,
            virtualNowPlaying = uiState.virtualNowPlaying,
            candidateMovies = uiState.candidateMovies,
            candidateChannels = uiState.channels,
            isCreating = uiState.isCreatingVirtualChannel,
            onDismiss = { onAction(LiveAction.CloseVirtualChannelSheet) },
            onCreateVirtualChannel = { name, items ->
                onAction(LiveAction.CreateVirtualChannel(name, items))
            },
            onDeleteVirtualChannel = { id ->
                onAction(LiveAction.DeleteVirtualChannel(id))
            },
            onPlayVirtualChannel = { vc ->
                onAction(LiveAction.CloseVirtualChannelSheet)
                onAction(LiveAction.PlayVirtualChannel(vc))
            },
        )
    }
}

@Composable
private fun ChannelListContent(
    channels: List<LiveChannel>,
    nowNextByChannelId: Map<String, ChannelNowNext>,
    nowTs: Long,
    hasMoreChannels: Boolean,
    isLoadingMore: Boolean,
    onLoadMore: () -> Unit,
    onPlayChannel: (LiveChannel) -> Unit,
    onToggleFavorite: (LiveChannel) -> Unit,
    onAddToMultiView: (LiveChannel) -> Unit,
    onRecordChannel: (LiveChannel) -> Unit,
) {
    val listState = rememberLazyListState()

    LaunchedEffect(listState, channels.size, hasMoreChannels) {
        snapshotFlow {
            listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
        }
            .distinctUntilChanged()
            .collect { lastIdx ->
                if (hasMoreChannels && lastIdx >= (channels.size - 15).coerceAtLeast(0)) {
                    onLoadMore()
                }
            }
    }

    LazyColumn(
        state = listState,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        itemsIndexed(
            items = channels,
            key = { _, ch -> ch.id },
        ) { _, channel ->
            val nowNext = nowNextByChannelId[channel.id]
            LiveChannelCard(
                channel = channel,
                nowNext = nowNext,
                nowTs = nowTs,
                onPlay = { onPlayChannel(channel) },
                onToggleFavorite = { onToggleFavorite(channel) },
                onAddToMultiView = { onAddToMultiView(channel) },
                onRecord = { onRecordChannel(channel) },
            )
        }
        if (isLoadingMore) {
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                }
            }
        }
        item { Spacer(Modifier.height(80.dp)) }
    }
}

@Composable
private fun LiveChannelCard(
    channel: LiveChannel,
    nowNext: ChannelNowNext?,
    nowTs: Long,
    onPlay: () -> Unit,
    onToggleFavorite: () -> Unit,
    onAddToMultiView: () -> Unit,
    onRecord: () -> Unit,
) {
    ElevatedCard(
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onPlay),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.size(50.dp),
            ) {
                if (!channel.logoUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = channel.logoUrl,
                        contentDescription = channel.name,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(6.dp),
                    )
                } else {
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                        Icon(
                            imageVector = Icons.Rounded.Tv,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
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
                    channel.streamNumber?.let { num ->
                        Text(
                            text = "#$num",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Text(
                        text = channel.name,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (channel.catchupMode != CatchupMode.NONE) {
                        Icon(
                            imageVector = Icons.Rounded.History,
                            contentDescription = "Catch-up supported",
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.secondary,
                        )
                    }
                }

                val nowProg = nowNext?.now
                if (nowProg != null) {
                    Text(
                        text = "Now: ${nowProg.title}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    LinearProgressIndicator(
                        progress = { EpgViewportMath.programProgress(nowProg.startTs, nowProg.endTs, nowTs) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                            .clip(RoundedCornerShape(2.dp)),
                    )
                    nowNext.next?.let { nextProg ->
                        Text(
                            text = "Next: ${nextProg.title}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                } else {
                    Text(
                        text = channel.categoryName,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onRecord) {
                    Icon(
                        imageVector = Icons.Rounded.FiberManualRecord,
                        contentDescription = "Record",
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.error,
                    )
                }
                IconButton(onClick = onAddToMultiView) {
                    Icon(
                        imageVector = Icons.Rounded.GridView,
                        contentDescription = "Add to Multi-View",
                        modifier = Modifier.size(20.dp),
                    )
                }
                IconButton(onClick = onToggleFavorite) {
                    Icon(
                        imageVector = if (channel.isFavorite) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                        contentDescription = if (channel.isFavorite) "Remove favorite" else "Add favorite",
                        tint = if (channel.isFavorite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun VirtualChannelListContent(
    virtualChannels: List<VirtualChannel>,
    nowPlayingMap: Map<String, VirtualNowPlaying>,
    onPlay: (VirtualChannel) -> Unit,
    onOpenBuilder: () -> Unit,
) {
    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        item {
            TextButton(onClick = onOpenBuilder) {
                Icon(Icons.Rounded.AutoAwesomeMotion, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Create or Manage 24/7 Channels")
            }
        }
        itemsIndexed(virtualChannels, key = { _, vc -> vc.id }) { _, vc ->
            val nowPlaying = nowPlayingMap[vc.id]
            ElevatedCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onPlay(vc) },
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(vc.name, style = MaterialTheme.typography.titleMedium)
                        val info = if (nowPlaying != null) {
                            "Playing now: ${nowPlaying.entry.title}"
                        } else {
                            "${vc.itemCount} items • ${vc.totalDurationSecs / 60L} min loop"
                        }
                        Text(
                            text = info,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = "Play",
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
    }
}
