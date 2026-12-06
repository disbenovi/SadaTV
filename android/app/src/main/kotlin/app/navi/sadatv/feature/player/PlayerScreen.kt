package app.navi.sadatv.feature.player

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioManager
import android.util.Rational
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.AspectRatio
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.BrightnessHigh
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Equalizer
import androidx.compose.material.icons.rounded.FiberManualRecord
import androidx.compose.material.icons.rounded.Forward10
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.ui.PlayerView
import app.navi.sadatv.LocalPipBridge
import app.navi.sadatv.core.player.EqualizerController
import app.navi.sadatv.core.player.EqualizerState
import app.navi.sadatv.core.player.MediaTrackInfo
import app.navi.sadatv.core.player.PlaybackLoadState
import app.navi.sadatv.core.player.PlayerController
import app.navi.sadatv.core.player.SleepTimerManager
import app.navi.sadatv.core.player.SleepTimerState
import kotlinx.coroutines.delay
import uniffi.tivi_core.LiveChannel
import kotlin.math.roundToInt

private enum class ActivePlayerSheet {
    NONE,
    ZAP_DRAWER,
    TRACKS,
    EQUALIZER,
    SLEEP_TIMER,
    SPEED,
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerScreen(
    playerController: PlayerController,
    zapChannels: List<LiveChannel>,
    onNavigateBack: () -> Unit,
    onOpenMultiView: (currentStreamId: String?) -> Unit,
    onRequestRecord: (streamId: String, title: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val pipBridge = LocalPipBridge.current
    val audioManager = remember(context) { context.getSystemService(AudioManager::class.java) }

    val uiState by playerController.uiState.collectAsStateWithLifecycle()
    val eqState by playerController.equalizer.state.collectAsStateWithLifecycle()
    val sleepState by playerController.sleepTimer.state.collectAsStateWithLifecycle()
    val isInPip by pipBridge.isInPictureInPicture.collectAsStateWithLifecycle()

    var controlsVisible by remember { mutableStateOf(true) }
    var activeSheet by remember { mutableStateOf(ActivePlayerSheet.NONE) }
    var interactionNonce by remember { mutableIntStateOf(0) }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }

    var gestureHudLabel by remember { mutableStateOf<String?>(null) }
    var brightnessFraction by remember { mutableFloatStateOf(0.5f) }
    var volumeFraction by remember {
        val current = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 5
        val max = (audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15).coerceAtLeast(1)
        mutableFloatStateOf(current.toFloat() / max.toFloat())
    }

    val playerViewRef = remember { mutableStateOf<PlayerView?>(null) }

    DisposableEffect(playerController) {
        playerController.setFullscreen(true)
        pipBridge.autoEnterPipProvider = {
            if (playerController.uiState.value.loadState is PlaybackLoadState.Ready) {
                Rational(16, 9)
            } else {
                null
            }
        }
        onDispose {
            pipBridge.autoEnterPipProvider = null
            playerController.setFullscreen(false)
        }
    }

    // Re-apply aspect ratio whenever aspectMode changes
    LaunchedEffect(uiState.aspectMode, playerViewRef.value) {
        playerViewRef.value?.let { playerController.applyAspectModeToView(it) }
    }

    // Auto-hide controls after 4s of active playback; stay visible when paused or buffering.
    LaunchedEffect(
        controlsVisible,
        uiState.loadState,
        activeSheet,
        isInPip,
        interactionNonce,
    ) {
        if (!controlsVisible) return@LaunchedEffect
        val autoHide = PlayerGestureLogic.shouldAutoHideControls(
            loadState = uiState.loadState,
            hasOpenSheet = activeSheet != ActivePlayerSheet.NONE,
            isInPip = isInPip,
        )
        if (autoHide) {
            delay(PlayerGestureLogic.AUTO_HIDE_TIMEOUT_MS)
            controlsVisible = false
        }
    }

    LaunchedEffect(gestureHudLabel) {
        if (gestureHudLabel != null) {
            delay(1_100L)
            gestureHudLabel = null
        }
    }

    BackHandler {
        if (activeSheet != ActivePlayerSheet.NONE) {
            activeSheet = ActivePlayerSheet.NONE
        } else {
            onNavigateBack()
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .onSizeChanged { containerSize = it }
            .pointerInput(isInPip) {
                if (isInPip) return@pointerInput
                detectTapGestures(
                    onTap = {
                        controlsVisible = !controlsVisible
                        interactionNonce++
                    },
                    onDoubleTap = { offset ->
                        val zone = PlayerGestureLogic.classifyHorizontalZone(
                            offset.x,
                            containerSize.width.toFloat(),
                        )
                        when (zone) {
                            DoubleTapZone.LEFT -> {
                                playerController.seekBy(-PlayerGestureLogic.DOUBLE_TAP_SEEK_MS)
                                gestureHudLabel = "-10s"
                            }
                            DoubleTapZone.RIGHT -> {
                                playerController.seekBy(PlayerGestureLogic.DOUBLE_TAP_SEEK_MS)
                                gestureHudLabel = "+10s"
                            }
                            DoubleTapZone.CENTER -> {
                                playerController.togglePlayPause()
                                controlsVisible = true
                            }
                        }
                        interactionNonce++
                    },
                )
            }
            .pointerInput(isInPip, containerSize) {
                if (isInPip) return@pointerInput
                detectVerticalDragGestures(
                    onVerticalDrag = { change, dragAmount ->
                        change.consume()
                        val isLeftHalf = change.position.x < containerSize.width / 2f
                        if (isLeftHalf) {
                            val next = PlayerGestureLogic.computeBrightnessAfterVerticalDrag(
                                currentBrightness = brightnessFraction,
                                dragDeltaY = dragAmount,
                                containerHeightPx = containerSize.height.toFloat(),
                            )
                            brightnessFraction = next
                            activity?.window?.let { win ->
                                win.attributes = win.attributes.apply {
                                    screenBrightness = next
                                }
                            }
                            gestureHudLabel = "Brightness ${(next * 100f).roundToInt()}%"
                        } else {
                            val next = PlayerGestureLogic.computeVolumeFractionAfterVerticalDrag(
                                currentFraction = volumeFraction,
                                dragDeltaY = dragAmount,
                                containerHeightPx = containerSize.height.toFloat(),
                            )
                            volumeFraction = next
                            val maxVol = audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15
                            val targetIdx = PlayerGestureLogic.volumeIndexFromFraction(next, maxVol)
                            audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, targetIdx, 0)
                            gestureHudLabel = "Volume ${(next * 100f).roundToInt()}%"
                        }
                    },
                )
            },
    ) {
        // Native Media3 PlayerView bound to app-scoped PlayerController
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = false
                    keepScreenOn = true
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    playerViewRef.value = this
                    playerController.attachPlayerView(this)
                }
            },
            update = { view ->
                playerViewRef.value = view
                playerController.attachPlayerView(view)
            },
            onRelease = { view ->
                playerController.detachPlayerView(view)
                if (playerViewRef.value === view) {
                    playerViewRef.value = null
                }
            },
            modifier = Modifier.fillMaxSize(),
        )

        // Gesture HUD indicator (Brightness / Volume / ±10s Seek)
        AnimatedVisibility(
            visible = !isInPip && gestureHudLabel != null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.Center),
        ) {
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = Color.Black.copy(alpha = 0.72f),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val text = gestureHudLabel.orEmpty()
                    val icon = when {
                        text.startsWith("Brightness") -> Icons.Rounded.BrightnessHigh
                        text.startsWith("Volume") -> Icons.AutoMirrored.Rounded.VolumeUp
                        text.startsWith("-") -> Icons.Rounded.Replay10
                        else -> Icons.Rounded.Forward10
                    }
                    Icon(icon, contentDescription = null, tint = Color.White)
                    Text(
                        text = text,
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White,
                    )
                }
            }
        }

        // Buffering & Error Overlays (always visible even when chrome fades)
        when (val loadState = uiState.loadState) {
            is PlaybackLoadState.Buffering -> {
                if (!isInPip) {
                    CircularProgressIndicator(
                        modifier = Modifier.align(Alignment.Center),
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            is PlaybackLoadState.Failed -> {
                if (!isInPip) {
                    ElevatedCard(
                        colors = CardDefaults.elevatedCardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f),
                        ),
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(24.dp),
                    ) {
                        Column(
                            modifier = Modifier.padding(20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                text = PlayerGestureLogic.errorMessageForCode(loadState.code),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            if (loadState.canRetry) {
                                Button(onClick = { playerController.retry() }) {
                                    Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Retry")
                                }
                            }
                        }
                    }
                }
            }
            else -> Unit
        }

        // Player Controls Chrome (hidden in PiP)
        AnimatedVisibility(
            visible = !isInPip && controlsVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize(),
        ) {
            val active = uiState.active
            val isPlaying = (uiState.loadState as? PlaybackLoadState.Ready)?.isPlaying == true

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                Color.Black.copy(alpha = 0.7f),
                                Color.Transparent,
                                Color.Transparent,
                                Color.Black.copy(alpha = 0.78f),
                            ),
                        ),
                    ),
            ) {
                // Top Overlay Bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                        .align(Alignment.TopCenter),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onNavigateBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back",
                            tint = Color.White,
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = active?.title ?: "SadaTV Player",
                            style = MaterialTheme.typography.titleMedium,
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val badge = buildString {
                            if (active?.isLive == true) append("LIVE")
                            if (active?.isCatchup == true) append("CATCH-UP")
                            if (active?.isLocalOffline == true) {
                                if (isNotEmpty()) append(" • ")
                                append("OFFLINE")
                            }
                            active?.subtitle?.takeIf { it.isNotBlank() }?.let { sub ->
                                if (isNotEmpty()) append(" • ")
                                append(sub)
                            }
                        }
                        if (badge.isNotEmpty()) {
                            Text(
                                text = badge,
                                style = MaterialTheme.typography.labelSmall,
                                color = Color.White.copy(alpha = 0.78f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    IconButton(
                        onClick = {
                            interactionNonce++
                            val next = PlayerGestureLogic.nextAspectMode(uiState.aspectMode)
                            playerController.setAspectMode(next)
                        },
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.AspectRatio,
                            contentDescription = "Aspect Mode (${uiState.aspectMode.displayName})",
                            tint = Color.White,
                        )
                    }
                    if (active != null) {
                        IconButton(
                            onClick = { onRequestRecord(active.streamId, active.title) },
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.FiberManualRecord,
                                contentDescription = "Record",
                                tint = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                    IconButton(onClick = { onOpenMultiView(active?.streamId) }) {
                        Icon(
                            imageVector = Icons.Rounded.GridView,
                            contentDescription = "Open in Multi-View",
                            tint = Color.White,
                        )
                    }
                    IconButton(onClick = { pipBridge.requestPip(Rational(16, 9)) }) {
                        Icon(
                            imageVector = Icons.Rounded.PictureInPictureAlt,
                            contentDescription = "Picture-in-Picture",
                            tint = Color.White,
                        )
                    }
                }

                // Center Transport Controls
                if (uiState.loadState !is PlaybackLoadState.Failed) {
                    Row(
                        modifier = Modifier.align(Alignment.Center),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(24.dp),
                    ) {
                        if (uiState.canZapPrevious) {
                            FilledTonalIconButton(
                                onClick = {
                                    interactionNonce++
                                    playerController.zapPrevious()
                                },
                                modifier = Modifier.size(52.dp),
                            ) {
                                Icon(Icons.Rounded.SkipPrevious, contentDescription = "Previous Channel")
                            }
                        } else {
                            FilledTonalIconButton(
                                onClick = {
                                    interactionNonce++
                                    playerController.seekBy(-PlayerGestureLogic.DOUBLE_TAP_SEEK_MS)
                                },
                                modifier = Modifier.size(52.dp),
                            ) {
                                Icon(Icons.Rounded.Replay10, contentDescription = "Rewind 10s")
                            }
                        }

                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .size(68.dp)
                                .clickable {
                                    interactionNonce++
                                    playerController.togglePlayPause()
                                },
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                    contentDescription = if (isPlaying) "Pause" else "Play",
                                    tint = MaterialTheme.colorScheme.onPrimary,
                                    modifier = Modifier.size(34.dp),
                                )
                            }
                        }

                        if (uiState.canZapNext) {
                            FilledTonalIconButton(
                                onClick = {
                                    interactionNonce++
                                    playerController.zapNext()
                                },
                                modifier = Modifier.size(52.dp),
                            ) {
                                Icon(Icons.Rounded.SkipNext, contentDescription = "Next Channel")
                            }
                        } else {
                            FilledTonalIconButton(
                                onClick = {
                                    interactionNonce++
                                    playerController.seekBy(PlayerGestureLogic.DOUBLE_TAP_SEEK_MS)
                                },
                                modifier = Modifier.size(52.dp),
                            ) {
                                Icon(Icons.Rounded.Forward10, contentDescription = "Forward 10s")
                            }
                        }
                    }
                }

                // Bottom Scrubber & Tool Sheets
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (active != null && !active.isLive && active.durationMs > 0L) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = PlayerGestureLogic.formatDurationMs(active.positionMs),
                                style = MaterialTheme.typography.labelSmall,
                                color = Color.White,
                            )
                            Slider(
                                value = (active.positionMs.toFloat() / active.durationMs.coerceAtLeast(1L).toFloat())
                                    .coerceIn(0f, 1f),
                                onValueChange = { fraction ->
                                    interactionNonce++
                                    playerController.seekTo((fraction * active.durationMs).toLong())
                                },
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = PlayerGestureLogic.formatDurationMs(active.durationMs),
                                style = MaterialTheme.typography.labelSmall,
                                color = Color.White,
                            )
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        AssistChip(
                            onClick = { activeSheet = ActivePlayerSheet.ZAP_DRAWER },
                            leadingIcon = {
                                Icon(
                                    Icons.AutoMirrored.Rounded.QueueMusic,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                            },
                            label = { Text("Channels") },
                        )
                        AssistChip(
                            onClick = { activeSheet = ActivePlayerSheet.TRACKS },
                            leadingIcon = {
                                Icon(Icons.Rounded.Subtitles, contentDescription = null, modifier = Modifier.size(16.dp))
                            },
                            label = { Text("Audio / Subtitles") },
                        )
                        AssistChip(
                            onClick = { activeSheet = ActivePlayerSheet.EQUALIZER },
                            leadingIcon = {
                                Icon(Icons.Rounded.Equalizer, contentDescription = null, modifier = Modifier.size(16.dp))
                            },
                            label = { Text("EQ (${eqState.presetName})") },
                        )
                        AssistChip(
                            onClick = { activeSheet = ActivePlayerSheet.SPEED },
                            leadingIcon = {
                                Icon(Icons.Rounded.Speed, contentDescription = null, modifier = Modifier.size(16.dp))
                            },
                            label = { Text("${uiState.playbackSpeed}x") },
                        )
                        AssistChip(
                            onClick = { activeSheet = ActivePlayerSheet.SLEEP_TIMER },
                            leadingIcon = {
                                Icon(Icons.Rounded.Bedtime, contentDescription = null, modifier = Modifier.size(16.dp))
                            },
                            label = {
                                Text(
                                    if (sleepState.isActive) {
                                        "Sleep ${PlayerGestureLogic.formatDurationMs(sleepState.remainingMillis)}"
                                    } else {
                                        "Sleep Timer"
                                    },
                                )
                            },
                        )
                        AssistChip(
                            onClick = {
                                interactionNonce++
                                playerController.setAspectMode(
                                    PlayerGestureLogic.nextAspectMode(uiState.aspectMode),
                                )
                            },
                            label = { Text("Aspect: ${uiState.aspectMode.displayName}") },
                        )
                    }
                }
            }
        }
    }

    when (activeSheet) {
        ActivePlayerSheet.NONE -> Unit
        ActivePlayerSheet.ZAP_DRAWER -> {
            ChannelZapSheet(
                channels = zapChannels,
                activeStreamId = uiState.active?.streamId,
                onSelectIndex = { idx ->
                    val clamped = PlayerGestureLogic.clampZapTargetIndex(idx, zapChannels.size)
                    if (clamped >= 0) {
                        if (uiState.channelQueueSize == zapChannels.size) {
                            playerController.zapToIndex(clamped)
                        } else {
                            playerController.playChannelList(zapChannels, startIndex = clamped)
                        }
                    }
                    activeSheet = ActivePlayerSheet.NONE
                },
                onDismiss = { activeSheet = ActivePlayerSheet.NONE },
            )
        }
        ActivePlayerSheet.TRACKS -> {
            TracksPickerSheet(
                audioTracks = uiState.active?.audioTracks.orEmpty(),
                subtitleTracks = uiState.active?.subtitleTracks.orEmpty(),
                onSelectAudio = { g, t -> playerController.selectAudioTrack(g, t) },
                onSelectSubtitle = { g, t -> playerController.selectSubtitleTrack(g, t) },
                onDisableSubtitles = { playerController.disableSubtitles() },
                onDismiss = { activeSheet = ActivePlayerSheet.NONE },
            )
        }
        ActivePlayerSheet.EQUALIZER -> {
            EqualizerSheet(
                state = eqState,
                controller = playerController.equalizer,
                onDismiss = { activeSheet = ActivePlayerSheet.NONE },
            )
        }
        ActivePlayerSheet.SPEED -> {
            SpeedPickerSheet(
                currentSpeed = uiState.playbackSpeed,
                onSelectSpeed = { speed ->
                    playerController.setPlaybackSpeed(speed)
                    activeSheet = ActivePlayerSheet.NONE
                },
                onDismiss = { activeSheet = ActivePlayerSheet.NONE },
            )
        }
        ActivePlayerSheet.SLEEP_TIMER -> {
            SleepTimerSheet(
                state = sleepState,
                manager = playerController.sleepTimer,
                onDismiss = { activeSheet = ActivePlayerSheet.NONE },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChannelZapSheet(
    channels: List<LiveChannel>,
    activeStreamId: String?,
    onSelectIndex: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Channel Zap Drawer", style = MaterialTheme.typography.titleLarge)
            if (channels.isEmpty()) {
                Text(
                    text = "Open Live TV to populate your channel zap list.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 24.dp),
                )
            } else {
                LazyColumn(modifier = Modifier.height(340.dp)) {
                    itemsIndexed(channels, key = { _, ch -> ch.id }) { idx, ch ->
                        val isSelected = ch.id == activeStreamId
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelectIndex(idx) }
                                .padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = ch.streamNumber?.let { "$it. ${ch.name}" } ?: ch.name,
                                style = MaterialTheme.typography.bodyLarge,
                                color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                            if (isSelected) {
                                Icon(
                                    Icons.Rounded.Check,
                                    contentDescription = "Playing",
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TracksPickerSheet(
    audioTracks: List<MediaTrackInfo>,
    subtitleTracks: List<MediaTrackInfo>,
    onSelectAudio: (groupIndex: Int, trackIndex: Int) -> Unit,
    onSelectSubtitle: (groupIndex: Int, trackIndex: Int) -> Unit,
    onDisableSubtitles: () -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                Text("Audio & Subtitles", style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(6.dp))
                Text("Audio Tracks", style = MaterialTheme.typography.titleSmall)
            }
            if (audioTracks.isEmpty()) {
                item {
                    Text(
                        text = "No selectable audio tracks reported yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                itemsIndexed(audioTracks, key = { idx, t -> "a-$idx-${t.id}" }) { _, track ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelectAudio(track.groupIndex, track.trackIndex) }
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(track.label, style = MaterialTheme.typography.bodyLarge)
                            track.codecs?.let { codec ->
                                Text(
                                    text = codec,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        if (track.isSelected) {
                            Icon(Icons.Rounded.Check, contentDescription = "Selected", tint = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }

            item {
                HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Subtitles", style = MaterialTheme.typography.titleSmall)
                    TextButton(onClick = onDisableSubtitles) {
                        Text("Turn Off")
                    }
                }
            }

            if (subtitleTracks.isEmpty()) {
                item {
                    Text(
                        text = "No subtitle tracks available on this stream.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(24.dp))
                }
            } else {
                itemsIndexed(subtitleTracks, key = { idx, t -> "s-$idx-${t.id}" }) { _, track ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelectSubtitle(track.groupIndex, track.trackIndex) }
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(track.label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                        if (track.isSelected) {
                            Icon(Icons.Rounded.Check, contentDescription = "Selected", tint = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
                item { Spacer(Modifier.height(24.dp)) }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EqualizerSheet(
    state: EqualizerState,
    controller: EqualizerController,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Hardware Equalizer", style = MaterialTheme.typography.titleLarge)
                Switch(
                    checked = state.isEnabled,
                    onCheckedChange = { controller.setEnabled(it) },
                    enabled = state.isAvailable,
                )
            }

            if (!state.isAvailable) {
                Text(
                    text = "Hardware AudioFX attaches once audio playback begins on a supported output.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                state.availablePresets.forEach { preset ->
                    FilterChip(
                        selected = state.presetName.equals(preset, ignoreCase = true),
                        onClick = { controller.applyPreset(preset) },
                        label = { Text(preset) },
                    )
                }
            }

            Text(
                text = "Dialogue Boost: +${state.loudnessBoostMb / 100f} dB",
                style = MaterialTheme.typography.labelLarge,
            )
            Slider(
                value = state.loudnessBoostMb.toFloat(),
                onValueChange = { controller.setLoudnessBoost(it.roundToInt()) },
                valueRange = 0f..state.maxLoudnessBoostMb.coerceAtLeast(100).toFloat(),
            )

            state.bands.forEach { band ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "${band.centerFreqHz} Hz",
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.width(64.dp),
                    )
                    Slider(
                        value = band.levelMillibels.toFloat(),
                        onValueChange = { controller.setBandLevel(band.bandIndex, it.roundToInt()) },
                        valueRange = band.minLevelMillibels.toFloat()..band.maxLevelMillibels.coerceAtLeast(band.minLevelMillibels + 1).toFloat(),
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            Spacer(Modifier.height(20.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SpeedPickerSheet(
    currentSpeed: Float,
    onSelectSpeed: (Float) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("Playback Speed", style = MaterialTheme.typography.titleLarge)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PlayerGestureLogic.SPEED_PRESETS.forEach { speed ->
                    FilterChip(
                        selected = kotlin.math.abs(currentSpeed - speed) < 0.01f,
                        onClick = { onSelectSpeed(speed) },
                        label = { Text("${speed}x") },
                    )
                }
            }
            Spacer(Modifier.height(20.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SleepTimerSheet(
    state: SleepTimerState,
    manager: SleepTimerManager,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Sleep Timer", style = MaterialTheme.typography.titleLarge)
            if (state.isActive) {
                Text(
                    text = if (state.isFadingOut) {
                        "Fading out... ${PlayerGestureLogic.formatDurationMs(state.remainingMillis)}"
                    } else {
                        "Remaining: ${PlayerGestureLogic.formatDurationMs(state.remainingMillis)}"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(15, 30, 45, 60, 90).forEach { mins ->
                    FilledTonalButton(
                        onClick = {
                            manager.startMinutes(mins)
                            onDismiss()
                        },
                    ) {
                        Text("${mins}m")
                    }
                }
            }
            if (state.isActive) {
                TextButton(
                    onClick = {
                        manager.cancel()
                        onDismiss()
                    },
                ) {
                    Text("Cancel Sleep Timer")
                }
            }
            Spacer(Modifier.height(20.dp))
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
