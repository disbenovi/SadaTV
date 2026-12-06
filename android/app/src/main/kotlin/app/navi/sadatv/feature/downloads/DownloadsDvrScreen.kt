package app.navi.sadatv.feature.downloads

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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.FiberManualRecord
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.navi.sadatv.core.downloads.OfflineStorageGuard
import uniffi.tivi_core.DownloadStatus
import uniffi.tivi_core.DownloadSyncRule
import uniffi.tivi_core.DownloadTaskItem
import uniffi.tivi_core.DvrJob
import uniffi.tivi_core.DvrStatus
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadsDvrScreen(
    uiState: DownloadsDvrUiState,
    onAction: (DownloadsDvrAction) -> Unit,
    onOpenSearch: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { Text("Downloads & DVR") },
                actions = {
                    IconButton(onClick = { onAction(DownloadsDvrAction.Refresh) }) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "Refresh")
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
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "storage-meter") {
                StorageMeterCard(storage = uiState.storage)
            }

            if (uiState.errorMessage != null) {
                item(key = "error-banner") {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                        ),
                        shape = RoundedCornerShape(16.dp),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = uiState.errorMessage,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { onAction(DownloadsDvrAction.DismissError) }) {
                                Text("Dismiss")
                            }
                        }
                    }
                }
            }

            item(key = "hub-tabs") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DownloadsHubTab.entries.forEach { tab ->
                        val count = when (tab) {
                            DownloadsHubTab.TRANSFERS -> uiState.activeDownloads.size
                            DownloadsHubTab.OFFLINE -> uiState.completedDownloads.size
                            DownloadsHubTab.AUTO_SYNC -> uiState.syncRules.size
                            DownloadsHubTab.DVR -> uiState.dvrJobs.size
                        }
                        FilterChip(
                            selected = uiState.selectedTab == tab,
                            onClick = { onAction(DownloadsDvrAction.SelectTab(tab)) },
                            label = { Text("${tab.label} ($count)") },
                        )
                    }
                }
            }

            if (uiState.isLoading) {
                item(key = "loading") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 32.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator()
                    }
                }
            } else {
                when (uiState.selectedTab) {
                    DownloadsHubTab.TRANSFERS -> {
                        if (uiState.activeDownloads.isEmpty()) {
                            item(key = "empty-transfers") {
                                EmptyHubCard(
                                    title = "No active transfers",
                                    subtitle = "Download any movie or episode from Movies or Series to watch offline.",
                                )
                            }
                        } else {
                            items(uiState.activeDownloads, key = { "dl-${it.id}" }) { task ->
                                ActiveDownloadCard(task = task, onAction = onAction)
                            }
                        }
                    }

                    DownloadsHubTab.OFFLINE -> {
                        if (uiState.completedDownloads.isEmpty()) {
                            item(key = "empty-offline") {
                                EmptyHubCard(
                                    title = "Offline library is empty",
                                    subtitle = "Completed movie and episode downloads appear here and play seamlessly in Airplane Mode.",
                                )
                            }
                        } else {
                            items(uiState.completedDownloads, key = { "off-${it.id}" }) { task ->
                                OfflineDownloadCard(task = task, onAction = onAction)
                            }
                        }
                    }

                    DownloadsHubTab.AUTO_SYNC -> {
                        item(key = "sync-header") {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = "Series Auto-Download Rules",
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                FilledTonalButton(
                                    onClick = { onAction(DownloadsDvrAction.RunAutoSyncNow) },
                                    enabled = !uiState.isSyncingRules,
                                ) {
                                    Icon(Icons.Rounded.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(if (uiState.isSyncingRules) "Syncing…" else "Sync Now")
                                }
                            }
                        }
                        if (uiState.syncRules.isEmpty()) {
                            item(key = "empty-rules") {
                                EmptyHubCard(
                                    title = "No series auto-sync rules",
                                    subtitle = "Open any Series detail page and enable Auto-Download to keep the next unwatched episodes ready offline.",
                                )
                            }
                        } else {
                            items(uiState.syncRules, key = { "rule-${it.seriesId}" }) { rule ->
                                SeriesSyncRuleCard(rule = rule, onAction = onAction)
                            }
                        }
                    }

                    DownloadsHubTab.DVR -> {
                        if (uiState.dvrJobs.isEmpty()) {
                            item(key = "empty-dvr") {
                                EmptyHubCard(
                                    title = "No DVR recordings or timers",
                                    subtitle = "Tap Record on a Live TV channel or schedule a future EPG programme to capture it locally.",
                                )
                            }
                        } else {
                            items(uiState.dvrJobs, key = { "dvr-${it.id}" }) { job ->
                                val liveBytes = uiState.liveDvrBytes[job.id] ?: job.bytesRecorded
                                DvrJobCard(job = job, liveBytes = liveBytes, onAction = onAction)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StorageMeterCard(storage: StorageSummaryUi) {
    val usedTotal = storage.downloadsBytes + storage.dvrBytes
    val denominator = (storage.freeBytes + usedTotal).coerceAtLeast(1L).toFloat()
    val usedFraction = (usedTotal.toFloat() / denominator).coerceIn(0f, 1f)

    ElevatedCard(
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Rounded.Storage,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Local Offline Storage",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            LinearProgressIndicator(
                progress = { usedFraction },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "VOD: ${OfflineStorageGuard.formatBytes(storage.downloadsBytes)}  •  DVR: ${OfflineStorageGuard.formatBytes(storage.dvrBytes)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "${OfflineStorageGuard.formatBytes(storage.freeBytes)} free",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Text(
                text = "Safety reserve floor: ${OfflineStorageGuard.formatBytes(storage.reserveBytes)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ActiveDownloadCard(
    task: DownloadTaskItem,
    onAction: (DownloadsDvrAction) -> Unit,
) {
    val total = task.totalBytes?.takeIf { it > 0L }
    val progress = if (total != null) {
        (task.bytesDownloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f)
    } else {
        null
    }

    ElevatedCard(
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = task.title,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val detail = buildString {
                        append(task.status.name.lowercase(Locale.US).replaceFirstChar { it.uppercase() })
                        append(" • ")
                        append(OfflineStorageGuard.formatBytes(task.bytesDownloaded))
                        if (total != null) {
                            append(" / ")
                            append(OfflineStorageGuard.formatBytes(total))
                        }
                    }
                    Text(
                        text = detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (task.status == DownloadStatus.DOWNLOADING || task.status == DownloadStatus.QUEUED) {
                    IconButton(onClick = { onAction(DownloadsDvrAction.PauseDownload(task.id)) }) {
                        Icon(Icons.Rounded.Pause, contentDescription = "Pause")
                    }
                } else {
                    IconButton(onClick = { onAction(DownloadsDvrAction.ResumeDownload(task.id)) }) {
                        Icon(Icons.Rounded.PlayArrow, contentDescription = "Resume")
                    }
                }
                IconButton(onClick = { onAction(DownloadsDvrAction.CancelOrDeleteDownload(task.id)) }) {
                    Icon(Icons.Rounded.Delete, contentDescription = "Cancel")
                }
            }
            if (progress != null) {
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else if (task.status == DownloadStatus.DOWNLOADING) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            task.errorReason?.let { reason ->
                Text(
                    text = reason,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun OfflineDownloadCard(
    task: DownloadTaskItem,
    onAction: (DownloadsDvrAction) -> Unit,
) {
    ElevatedCard(
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Rounded.DownloadDone,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = task.title,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "${task.kind.name} • ${OfflineStorageGuard.formatBytes(task.bytesDownloaded)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            FilledTonalButton(onClick = { onAction(DownloadsDvrAction.PlayOfflineDownload(task)) }) {
                Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text("Play")
            }
            IconButton(onClick = { onAction(DownloadsDvrAction.CancelOrDeleteDownload(task.id)) }) {
                Icon(Icons.Rounded.Delete, contentDescription = "Delete")
            }
        }
    }
}

@Composable
private fun SeriesSyncRuleCard(
    rule: DownloadSyncRule,
    onAction: (DownloadsDvrAction) -> Unit,
) {
    ElevatedCard(
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = rule.seriesTitle,
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Switch(
                    checked = rule.enabled,
                    onCheckedChange = { enabled ->
                        onAction(DownloadsDvrAction.UpdateSyncRule(rule.copy(enabled = enabled)))
                    },
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Keep unwatched episodes",
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = {
                            val next = (rule.keepUnwatchedCount.toInt() - 1).coerceAtLeast(1).toUInt()
                            onAction(DownloadsDvrAction.UpdateSyncRule(rule.copy(keepUnwatchedCount = next)))
                        },
                    ) {
                        Icon(Icons.Rounded.Remove, contentDescription = "Decrease")
                    }
                    Text(
                        text = rule.keepUnwatchedCount.toString(),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    IconButton(
                        onClick = {
                            val next = (rule.keepUnwatchedCount.toInt() + 1).coerceAtMost(20).toUInt()
                            onAction(DownloadsDvrAction.UpdateSyncRule(rule.copy(keepUnwatchedCount = next)))
                        },
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = "Increase")
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("Delete watched episodes", style = MaterialTheme.typography.bodySmall)
                Switch(
                    checked = rule.deleteWatched,
                    onCheckedChange = { checked ->
                        onAction(DownloadsDvrAction.UpdateSyncRule(rule.copy(deleteWatched = checked)))
                    },
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("Wi-Fi only", style = MaterialTheme.typography.bodySmall)
                Switch(
                    checked = rule.wifiOnly,
                    onCheckedChange = { checked ->
                        onAction(DownloadsDvrAction.UpdateSyncRule(rule.copy(wifiOnly = checked)))
                    },
                )
            }
        }
    }
}

@Composable
private fun DvrJobCard(
    job: DvrJob,
    liveBytes: Long,
    onAction: (DownloadsDvrAction) -> Unit,
) {
    ElevatedCard(
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val icon = when (job.status) {
                    DvrStatus.RECORDING -> Icons.Rounded.FiberManualRecord
                    DvrStatus.SCHEDULED -> Icons.Rounded.Schedule
                    else -> Icons.Rounded.DownloadDone
                }
                val tint = when (job.status) {
                    DvrStatus.RECORDING -> MaterialTheme.colorScheme.error
                    DvrStatus.SCHEDULED -> MaterialTheme.colorScheme.secondary
                    else -> MaterialTheme.colorScheme.primary
                }
                Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = job.title,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${job.channelName} • ${formatWindow(job.startTs, job.endTs)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                ) {
                    Text(
                        text = job.status.name,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = if (liveBytes > 0L) OfflineStorageGuard.formatBytes(liveBytes) else "Waiting to start",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (job.status == DvrStatus.RECORDING || job.status == DvrStatus.SCHEDULED) {
                        FilledTonalButton(onClick = { onAction(DownloadsDvrAction.StopOrCancelDvr(job.id)) }) {
                            Icon(Icons.Rounded.Stop, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(if (job.status == DvrStatus.RECORDING) "Stop" else "Cancel")
                        }
                    }
                    if (job.status == DvrStatus.COMPLETED && !job.localUri.isNullOrBlank()) {
                        FilledTonalButton(onClick = { onAction(DownloadsDvrAction.PlayDvrRecording(job)) }) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Play")
                        }
                    }
                    IconButton(onClick = { onAction(DownloadsDvrAction.DeleteDvr(job.id)) }) {
                        Icon(Icons.Rounded.Delete, contentDescription = "Delete recording")
                    }
                }
            }
            job.errorReason?.let { reason ->
                Text(
                    text = reason,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun EmptyHubCard(
    title: String,
    subtitle: String,
) {
    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(text = title, style = MaterialTheme.typography.titleMedium)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private val dvrTimeFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("MMM d, HH:mm", Locale.US)

private fun formatWindow(startTs: Long, endTs: Long): String {
    val zone = ZoneId.systemDefault()
    val start = Instant.ofEpochSecond(startTs).atZone(zone)
    val end = Instant.ofEpochSecond(endTs).atZone(zone)
    return "${dvrTimeFormatter.format(start)}–${DateTimeFormatter.ofPattern("HH:mm", Locale.US).format(end)}"
}
