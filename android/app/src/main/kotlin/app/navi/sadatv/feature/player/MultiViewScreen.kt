package app.navi.sadatv.feature.player

import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.ui.PlayerView
import app.navi.sadatv.core.player.MultiViewController
import app.navi.sadatv.core.player.MultiViewSlotState
import app.navi.sadatv.core.player.PlaybackLoadState
import app.navi.sadatv.core.player.PlayerController
import uniffi.tivi_core.LiveChannel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MultiViewScreen(
    multiViewController: MultiViewController,
    playerController: PlayerController,
    availableChannels: List<LiveChannel>,
    onNavigateBack: () -> Unit,
    onPromotedToFullscreen: (streamId: String, title: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val uiState by multiViewController.state.collectAsStateWithLifecycle()
    var showChannelPicker by remember { mutableStateOf(false) }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { Text("Multi-View (${uiState.slots.size}/${uiState.maxSlots})") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back",
                        )
                    }
                },
                actions = {
                    if (!uiState.isAtCapacity) {
                        FilledTonalButton(
                            onClick = { showChannelPicker = true },
                            modifier = Modifier.padding(end = 8.dp),
                        ) {
                            Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Add Stream")
                        }
                    }
                },
            )
        },
    ) { innerPadding ->
        val slots = uiState.slots
        if (slots.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(24.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = "Watch up to 4 Live Streams Together",
                        style = MaterialTheme.typography.titleLarge,
                    )
                    Text(
                        text = "Tap any tile to switch active audio focus, swap positions, or promote to fullscreen.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FilledTonalButton(onClick = { showChannelPicker = true }) {
                        Icon(Icons.Rounded.Add, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("Pick First Stream")
                    }
                }
            }
        } else {
            val rows = remember(slots) { slots.chunked(2) }
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                rows.forEach { rowSlots ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        rowSlots.forEach { slot ->
                            MultiViewTile(
                                slot = slot,
                                canSwap = slots.size > 1,
                                multiViewController = multiViewController,
                                onFocusAudio = { multiViewController.focusSlotAudio(slot.slotId) },
                                onSwapNext = {
                                    val nextIdx = (slot.index + 1) % slots.size
                                    multiViewController.swapSlots(slot.index, nextIdx)
                                },
                                onPromote = {
                                    val promoted = multiViewController.promoteToFullscreen(
                                        slotId = slot.slotId,
                                        playerController = playerController,
                                    )
                                    if (promoted) {
                                        onPromotedToFullscreen(slot.streamId, slot.title)
                                    }
                                },
                                onRemove = { multiViewController.removeSlot(slot.slotId) },
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxSize(),
                            )
                        }
                        if (rowSlots.size == 1 && slots.size > 1) {
                            OutlinedButton(
                                onClick = { showChannelPicker = true },
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxSize(),
                            ) {
                                Icon(Icons.Rounded.Add, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text("Add Stream")
                            }
                        }
                    }
                }
            }
        }
    }

    if (showChannelPicker) {
        ModalBottomSheet(onDismissRequest = { showChannelPicker = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Add Stream to Multi-View", style = MaterialTheme.typography.titleLarge)
                if (availableChannels.isEmpty()) {
                    Text(
                        text = "No live channels available. Add a playlist first.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 24.dp),
                    )
                } else {
                    LazyColumn(modifier = Modifier.height(340.dp)) {
                        items(availableChannels, key = { it.id }) { ch ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        multiViewController.addChannelSlot(
                                            channel = ch,
                                            focusAudio = uiState.slots.isEmpty(),
                                        )
                                        showChannelPicker = false
                                    }
                                    .padding(vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(ch.name, style = MaterialTheme.typography.bodyLarge)
                                    Text(
                                        text = ch.categoryName,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Icon(Icons.Rounded.Add, contentDescription = "Add")
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MultiViewTile(
    slot: MultiViewSlotState,
    canSwap: Boolean,
    multiViewController: MultiViewController,
    onFocusAudio: () -> Unit,
    onSwapNext: () -> Unit,
    onPromote: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val borderColor = if (slot.isPrimaryAudio) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
    }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(Color.Black)
            .border(
                width = if (slot.isPrimaryAudio) 2.5.dp else 1.dp,
                color = borderColor,
                shape = RoundedCornerShape(16.dp),
            )
            .clickable(onClick = onFocusAudio),
    ) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = false
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    multiViewController.attachSlotPlayerView(slot.slotId, this)
                }
            },
            update = { view ->
                multiViewController.attachSlotPlayerView(slot.slotId, view)
            },
            onRelease = { view ->
                multiViewController.detachSlotPlayerView(slot.slotId, view)
            },
            modifier = Modifier.fillMaxSize(),
        )

        when (val slotLoadState = slot.loadState) {
            is PlaybackLoadState.Buffering -> {
                CircularProgressIndicator(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(28.dp),
                    strokeWidth = 2.5.dp,
                )
            }
            is PlaybackLoadState.Failed -> {
                Surface(
                    color = Color.Black.copy(alpha = 0.75f),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.align(Alignment.Center),
                ) {
                    Text(
                        text = PlayerGestureLogic.errorMessageForCode(slotLoadState.code),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }
            else -> Unit
        }

        // Top-left title & audio indicator
        Surface(
            color = Color.Black.copy(alpha = 0.65f),
            shape = RoundedCornerShape(bottomEnd = 12.dp),
            modifier = Modifier.align(Alignment.TopStart),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    imageVector = if (slot.isMuted) {
                        Icons.AutoMirrored.Rounded.VolumeOff
                    } else {
                        Icons.AutoMirrored.Rounded.VolumeUp
                    },
                    contentDescription = if (slot.isMuted) "Muted" else "Active audio",
                    tint = if (slot.isPrimaryAudio) MaterialTheme.colorScheme.primary else Color.White,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = slot.title.ifBlank { "Stream ${slot.index + 1}" },
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // Bottom-right tile actions
        Surface(
            color = Color.Black.copy(alpha = 0.65f),
            shape = RoundedCornerShape(topStart = 12.dp),
            modifier = Modifier.align(Alignment.BottomEnd),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (canSwap) {
                    IconButton(onClick = onSwapNext, modifier = Modifier.size(34.dp)) {
                        Icon(
                            imageVector = Icons.Rounded.SwapHoriz,
                            contentDescription = "Swap slot",
                            tint = Color.White,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                IconButton(onClick = onPromote, modifier = Modifier.size(34.dp)) {
                    Icon(
                        imageVector = Icons.Rounded.Fullscreen,
                        contentDescription = "Fullscreen",
                        tint = Color.White,
                        modifier = Modifier.size(18.dp),
                    )
                }
                IconButton(onClick = onRemove, modifier = Modifier.size(34.dp)) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Close slot",
                        tint = Color.White,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}
