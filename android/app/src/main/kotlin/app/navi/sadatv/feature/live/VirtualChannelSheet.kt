package app.navi.sadatv.feature.live

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoAwesomeMotion
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import uniffi.tivi_core.LiveChannel
import uniffi.tivi_core.StreamKind
import uniffi.tivi_core.VirtualChannel
import uniffi.tivi_core.VirtualChannelItemInput
import uniffi.tivi_core.VirtualNowPlaying
import uniffi.tivi_core.VodMovie

private data class VirtualCandidate(
    val streamId: String,
    val kind: StreamKind,
    val title: String,
    val subtitle: String,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VirtualChannelSheet(
    virtualChannels: List<VirtualChannel>,
    virtualNowPlaying: Map<String, VirtualNowPlaying>,
    candidateMovies: List<VodMovie>,
    candidateChannels: List<LiveChannel>,
    isCreating: Boolean,
    onDismiss: () -> Unit,
    onCreateVirtualChannel: (name: String, items: List<VirtualChannelItemInput>) -> Unit,
    onDeleteVirtualChannel: (virtualChannelId: String) -> Unit,
    onPlayVirtualChannel: (VirtualChannel) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var channelName by remember { mutableStateOf("") }
    val selectedItems = remember { mutableStateListOf<VirtualCandidate>() }

    val candidates = remember(candidateMovies, candidateChannels) {
        buildList {
            candidateMovies.take(25).forEach { movie ->
                add(
                    VirtualCandidate(
                        streamId = movie.id,
                        kind = StreamKind.MOVIE,
                        title = movie.title,
                        subtitle = "Movie • ${movie.categoryName}",
                    ),
                )
            }
            candidateChannels.take(25).forEach { ch ->
                add(
                    VirtualCandidate(
                        streamId = ch.id,
                        kind = StreamKind.LIVE,
                        title = ch.name,
                        subtitle = "Live • ${ch.categoryName}",
                    ),
                )
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AutoAwesomeMotion,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Column {
                        Text(
                            text = "Virtual 24/7 Channels",
                            style = MaterialTheme.typography.titleLarge,
                        )
                        Text(
                            text = "Loop VOD movies or live streams on a continuous 24/7 schedule with automatic offset tuning.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            if (virtualChannels.isNotEmpty()) {
                item {
                    Text(
                        text = "Your 24/7 Channels",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                items(virtualChannels, key = { it.id }) { vc ->
                    val nowPlaying = virtualNowPlaying[vc.id]
                    ElevatedCard(
                        colors = CardDefaults.elevatedCardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onPlayVirtualChannel(vc) }
                                .padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = vc.name,
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                val subtitle = if (nowPlaying != null) {
                                    val minsIn = (nowPlaying.seekOffsetMs / 60_000L).coerceAtLeast(0L)
                                    val nextTitle = nowPlaying.nextEntry?.title?.let { " • Next: $it" }.orEmpty()
                                    "Now (${minsIn}m in): ${nowPlaying.entry.title}$nextTitle"
                                } else {
                                    "${vc.itemCount} items • ${vc.totalDurationSecs / 60L} min loop"
                                }
                                Text(
                                    text = subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            IconButton(onClick = { onPlayVirtualChannel(vc) }) {
                                Icon(
                                    imageVector = Icons.Rounded.PlayArrow,
                                    contentDescription = "Play ${vc.name}",
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                            IconButton(onClick = { onDeleteVirtualChannel(vc.id) }) {
                                Icon(
                                    imageVector = Icons.Rounded.DeleteOutline,
                                    contentDescription = "Delete ${vc.name}",
                                )
                            }
                        }
                    }
                }
            }

            item {
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                Text(
                    text = "Create New 24/7 Channel",
                    style = MaterialTheme.typography.titleSmall,
                )
            }

            item {
                OutlinedTextField(
                    value = channelName,
                    onValueChange = { channelName = it },
                    label = { Text("Channel Name") },
                    placeholder = { Text("24/7 Sci-Fi Marathon") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (candidates.isEmpty()) {
                item {
                    Text(
                        text = "Add a playlist with movies or live channels to build a 24/7 schedule.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                item {
                    Text(
                        text = "Pick Items (${selectedItems.size} selected)",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                items(candidates, key = { "${it.kind.name}-${it.streamId}" }) { item ->
                    val checked = selectedItems.any { it.streamId == item.streamId && it.kind == item.kind }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                if (checked) {
                                    selectedItems.removeAll { it.streamId == item.streamId && it.kind == item.kind }
                                } else {
                                    selectedItems.add(item)
                                }
                            }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = checked,
                            onCheckedChange = { isChecked ->
                                if (isChecked && !checked) {
                                    selectedItems.add(item)
                                } else if (!isChecked) {
                                    selectedItems.removeAll { it.streamId == item.streamId && it.kind == item.kind }
                                }
                            },
                        )
                        Spacer(Modifier.width(6.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = item.title,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = item.subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Icon(
                            imageVector = if (checked) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = if (checked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                        )
                    }
                }
            }

            item {
                Button(
                    onClick = {
                        onCreateVirtualChannel(
                            channelName,
                            selectedItems.map { VirtualChannelItemInput(it.streamId, it.kind) },
                        )
                        channelName = ""
                        selectedItems.clear()
                    },
                    enabled = !isCreating && channelName.isNotBlank() && selectedItems.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(if (isCreating) "Creating..." else "Create 24/7 Channel")
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}
