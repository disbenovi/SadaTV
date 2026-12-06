package app.navi.sadatv.feature.live

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.FiberManualRecord
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import kotlinx.coroutines.flow.distinctUntilChanged
import uniffi.tivi_core.EpgProgram
import uniffi.tivi_core.LiveChannel
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val CHANNEL_COL_WIDTH = 128.dp
private val ROW_HEIGHT = 72.dp
private val HEADER_HEIGHT = 40.dp
private const val DP_PER_MINUTE = 4.0f
private val TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

@Composable
fun EpgTimelineGrid(
    channels: List<LiveChannel>,
    programsByChannelId: Map<String, List<EpgProgram>>,
    windowStartTs: Long,
    windowEndTs: Long,
    nowTs: Long,
    hasMoreChannels: Boolean,
    onVisibleRangeChanged: (first: Int, last: Int) -> Unit,
    onLoadMoreChannels: () -> Unit,
    onShiftWindow: (deltaSecs: Long) -> Unit,
    onJumpToNow: () -> Unit,
    onPlayChannel: (LiveChannel) -> Unit,
    onPlayCatchup: (LiveChannel, EpgProgram) -> Unit,
    onRequestRecord: (LiveChannel, EpgProgram?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    val horizontalScrollState = rememberScrollState()
    val density = LocalDensity.current

    var selectedUpcoming by remember { mutableStateOf<Pair<LiveChannel, EpgProgram>?>(null) }

    val totalMinutes = ((windowEndTs - windowStartTs).coerceAtLeast(1800L) / 60f)
    val timelineWidthDp: Dp = (totalMinutes * DP_PER_MINUTE).dp

    LaunchedEffect(listState, channels.size) {
        snapshotFlow {
            val visible = listState.layoutInfo.visibleItemsInfo
            if (visible.isEmpty()) -1 to -1 else visible.first().index to visible.last().index
        }
            .distinctUntilChanged()
            .collect { (first, last) ->
                if (first >= 0 && last >= first) {
                    onVisibleRangeChanged(first, last)
                    if (hasMoreChannels && last >= (channels.size - 15).coerceAtLeast(0)) {
                        onLoadMoreChannels()
                    }
                }
            }
    }

    // Center initial scroll near "now" when the window jumps to now.
    LaunchedEffect(windowStartTs, windowEndTs) {
        if (nowTs in windowStartTs..windowEndTs) {
            val minutesFromStart = ((nowTs - windowStartTs) / 60f - 30f).coerceAtLeast(0f)
            val targetPx = with(density) { (minutesFromStart * DP_PER_MINUTE).dp.roundToPx() }
            horizontalScrollState.scrollTo(targetPx)
        } else {
            horizontalScrollState.scrollTo(0)
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
        // Window shift toolbar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = formatDayHeader(windowStartTs),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                IconButton(onClick = { onShiftWindow(-EpgViewportMath.DEFAULT_SHIFT_SECS) }) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowLeft,
                        contentDescription = "Earlier programs",
                    )
                }
                FilledTonalButton(onClick = onJumpToNow) {
                    Icon(Icons.Rounded.Schedule, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Now")
                }
                IconButton(onClick = { onShiftWindow(EpgViewportMath.DEFAULT_SHIFT_SECS) }) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                        contentDescription = "Later programs",
                    )
                }
            }
        }

        // Synchronized Time Ruler Header
        EpgTimeHeaderRow(
            windowStartTs = windowStartTs,
            windowEndTs = windowEndTs,
            nowTs = nowTs,
            timelineWidthDp = timelineWidthDp,
            horizontalScrollState = horizontalScrollState,
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        // LazyChannel Rows x Horizontal Programs
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
        ) {
            itemsIndexed(
                items = channels,
                key = { _, ch -> ch.id },
            ) { _, channel ->
                EpgChannelTimelineRow(
                    channel = channel,
                    programs = programsByChannelId[channel.id].orEmpty(),
                    windowStartTs = windowStartTs,
                    windowEndTs = windowEndTs,
                    nowTs = nowTs,
                    timelineWidthDp = timelineWidthDp,
                    horizontalScrollState = horizontalScrollState,
                    onPlayChannel = { onPlayChannel(channel) },
                    onProgramTap = { program ->
                        when {
                            program.startTs <= nowTs && program.endTs > nowTs -> {
                                onPlayChannel(channel)
                            }
                            EpgViewportMath.isCatchupEligible(channel, program, nowTs) -> {
                                onPlayCatchup(channel, program)
                            }
                            else -> {
                                selectedUpcoming = channel to program
                            }
                        }
                    },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
            }
        }
    }

    selectedUpcoming?.let { (channel, program) ->
        AlertDialog(
            onDismissRequest = { selectedUpcoming = null },
            title = { Text(program.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "${channel.name} • ${formatTimeRange(program.startTs, program.endTs)}",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    program.description?.takeIf { it.isNotBlank() }?.let { desc ->
                        Text(
                            text = desc,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 5,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        selectedUpcoming = null
                        onPlayChannel(channel)
                    },
                ) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Watch Channel")
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (program.startTs > nowTs) {
                        OutlinedButton(
                            onClick = {
                                selectedUpcoming = null
                                onRequestRecord(channel, program)
                            },
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.FiberManualRecord,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text("Record")
                        }
                    }
                    TextButton(onClick = { selectedUpcoming = null }) {
                        Text("Close")
                    }
                }
            },
        )
    }
}

@Composable
private fun EpgTimeHeaderRow(
    windowStartTs: Long,
    windowEndTs: Long,
    nowTs: Long,
    timelineWidthDp: Dp,
    horizontalScrollState: ScrollState,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(HEADER_HEIGHT)
            .background(MaterialTheme.colorScheme.surfaceContainerLow),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .width(CHANNEL_COL_WIDTH)
                .fillMaxHeight()
                .padding(horizontal = 10.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text(
                text = "Channel",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .horizontalScroll(horizontalScrollState),
        ) {
            Box(
                modifier = Modifier
                    .width(timelineWidthDp)
                    .fillMaxHeight(),
            ) {
                val slotWidthDp = (30f * DP_PER_MINUTE).dp
                val slotCount = ((windowEndTs - windowStartTs) / 1_800L).toInt().coerceAtLeast(1)
                Row(modifier = Modifier.fillMaxSize()) {
                    for (slot in 0 until slotCount) {
                        val slotTs = windowStartTs + slot * 1_800L
                        Box(
                            modifier = Modifier
                                .width(slotWidthDp)
                                .fillMaxHeight()
                                .padding(horizontal = 6.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            Text(
                                text = formatClock(slotTs),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                if (nowTs in windowStartTs..windowEndTs) {
                    val nowOffsetDp = (((nowTs - windowStartTs) / 60f) * DP_PER_MINUTE).dp
                    Box(
                        modifier = Modifier
                            .offset(x = nowOffsetDp)
                            .width(2.dp)
                            .fillMaxHeight()
                            .background(MaterialTheme.colorScheme.error),
                    )
                }
            }
        }
    }
}

@Composable
private fun EpgChannelTimelineRow(
    channel: LiveChannel,
    programs: List<EpgProgram>,
    windowStartTs: Long,
    windowEndTs: Long,
    nowTs: Long,
    timelineWidthDp: Dp,
    horizontalScrollState: ScrollState,
    onPlayChannel: () -> Unit,
    onProgramTap: (EpgProgram) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(ROW_HEIGHT),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Sticky-left channel info cell
        Row(
            modifier = Modifier
                .width(CHANNEL_COL_WIDTH)
                .fillMaxHeight()
                .clickable(onClick = onPlayChannel)
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.size(36.dp),
            ) {
                if (!channel.logoUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = channel.logoUrl,
                        contentDescription = channel.name,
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
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    channel.streamNumber?.let { num ->
                        Text(
                            text = "$num ",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    if (channel.isFavorite) {
                        Icon(
                            imageVector = Icons.Rounded.Star,
                            contentDescription = "Favorite",
                            modifier = Modifier.size(12.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                Text(
                    text = channel.name,
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // Horizontally synchronized program blocks
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .horizontalScroll(horizontalScrollState),
        ) {
            Box(
                modifier = Modifier
                    .width(timelineWidthDp)
                    .fillMaxHeight(),
            ) {
                if (programs.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerLow)
                            .clickable(onClick = onPlayChannel)
                            .padding(horizontal = 12.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        Text(
                            text = "Tap to watch ${channel.name}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                } else {
                    programs.forEach { program ->
                        val clippedStart = maxOf(program.startTs, windowStartTs)
                        val clippedEnd = minOf(program.endTs, windowEndTs)
                        if (clippedEnd > clippedStart) {
                            val offsetDp = (((clippedStart - windowStartTs) / 60f) * DP_PER_MINUTE).dp
                            val widthDp = (((clippedEnd - clippedStart) / 60f) * DP_PER_MINUTE).dp
                            val isNow = program.startTs <= nowTs && program.endTs > nowTs
                            val isCatchup = EpgViewportMath.isCatchupEligible(channel, program, nowTs)

                            EpgProgramCell(
                                program = program,
                                isNow = isNow,
                                isCatchup = isCatchup,
                                nowTs = nowTs,
                                onClick = { onProgramTap(program) },
                                modifier = Modifier
                                    .offset(x = offsetDp)
                                    .width(widthDp)
                                    .fillMaxHeight()
                                    .padding(horizontal = 1.dp, vertical = 4.dp),
                            )
                        }
                    }
                }

                if (nowTs in windowStartTs..windowEndTs) {
                    val nowOffsetDp = (((nowTs - windowStartTs) / 60f) * DP_PER_MINUTE).dp
                    Box(
                        modifier = Modifier
                            .offset(x = nowOffsetDp)
                            .width(2.dp)
                            .fillMaxHeight()
                            .background(MaterialTheme.colorScheme.error.copy(alpha = 0.85f)),
                    )
                }
            }
        }
    }
}

@Composable
private fun EpgProgramCell(
    program: EpgProgram,
    isNow: Boolean,
    isCatchup: Boolean,
    nowTs: Long,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val containerColor = when {
        isNow -> MaterialTheme.colorScheme.primaryContainer
        isCatchup -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.75f)
        else -> MaterialTheme.colorScheme.surfaceContainer
    }
    val contentColor = when {
        isNow -> MaterialTheme.colorScheme.onPrimaryContainer
        isCatchup -> MaterialTheme.colorScheme.onSecondaryContainer
        else -> MaterialTheme.colorScheme.onSurface
    }
    val borderColor = if (isNow) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
    }

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(containerColor)
            .border(width = if (isNow) 1.5.dp else 0.5.dp, color = borderColor, shape = RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (isCatchup) {
                Icon(
                    imageVector = Icons.Rounded.History,
                    contentDescription = "Catch-up available",
                    modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.secondary,
                )
            }
            Text(
                text = program.title,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (isNow) FontWeight.SemiBold else FontWeight.Medium,
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Text(
            text = formatTimeRange(program.startTs, program.endTs),
            style = MaterialTheme.typography.labelSmall,
            color = contentColor.copy(alpha = 0.78f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )

        if (isNow) {
            LinearProgressIndicator(
                progress = { EpgViewportMath.programProgress(program.startTs, program.endTs, nowTs) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp)
                    .clip(RoundedCornerShape(2.dp)),
            )
        }
    }
}

private fun formatClock(epochSecs: Long): String {
    return Instant.ofEpochSecond(epochSecs)
        .atZone(ZoneId.systemDefault())
        .toLocalTime()
        .format(TIME_FORMATTER)
}

private fun formatTimeRange(startTs: Long, endTs: Long): String {
    return "${formatClock(startTs)} – ${formatClock(endTs)}"
}

private fun formatDayHeader(epochSecs: Long): String {
    val date = Instant.ofEpochSecond(epochSecs)
        .atZone(ZoneId.systemDefault())
        .toLocalDate()
    return date.format(DateTimeFormatter.ofPattern("EEE, MMM d"))
}
