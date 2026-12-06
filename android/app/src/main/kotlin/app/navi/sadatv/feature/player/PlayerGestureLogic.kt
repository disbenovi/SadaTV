package app.navi.sadatv.feature.player

import app.navi.sadatv.core.player.AspectMode
import app.navi.sadatv.core.player.PlaybackLoadState
import app.navi.sadatv.core.player.PlayerErrorCode
import kotlin.math.roundToInt

enum class DoubleTapZone {
    LEFT,
    CENTER,
    RIGHT,
}

object PlayerGestureLogic {
    const val AUTO_HIDE_TIMEOUT_MS = 4_000L
    const val DOUBLE_TAP_SEEK_MS = 10_000L

    val SPEED_PRESETS = listOf(0.25f, 0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

    fun shouldAutoHideControls(
        loadState: PlaybackLoadState,
        hasOpenSheet: Boolean,
        isInPip: Boolean,
    ): Boolean {
        if (isInPip || hasOpenSheet) return false
        return loadState is PlaybackLoadState.Ready && loadState.isPlaying
    }

    fun classifyHorizontalZone(tapX: Float, widthPx: Float): DoubleTapZone {
        if (widthPx <= 0f) return DoubleTapZone.CENTER
        val ratio = (tapX / widthPx).coerceIn(0f, 1f)
        return when {
            ratio < 0.38f -> DoubleTapZone.LEFT
            ratio > 0.62f -> DoubleTapZone.RIGHT
            else -> DoubleTapZone.CENTER
        }
    }

    fun computeBrightnessAfterVerticalDrag(
        currentBrightness: Float,
        dragDeltaY: Float,
        containerHeightPx: Float,
    ): Float {
        if (containerHeightPx <= 0f) return currentBrightness.coerceIn(0.01f, 1f)
        val normalizedCurrent = if (currentBrightness < 0f) 0.5f else currentBrightness.coerceIn(0.01f, 1f)
        val delta = -dragDeltaY / (containerHeightPx * 0.75f)
        return (normalizedCurrent + delta).coerceIn(0.01f, 1f)
    }

    fun computeVolumeFractionAfterVerticalDrag(
        currentFraction: Float,
        dragDeltaY: Float,
        containerHeightPx: Float,
    ): Float {
        if (containerHeightPx <= 0f) return currentFraction.coerceIn(0f, 1f)
        val delta = -dragDeltaY / (containerHeightPx * 0.75f)
        return (currentFraction + delta).coerceIn(0f, 1f)
    }

    fun volumeIndexFromFraction(fraction: Float, maxVolume: Int): Int {
        if (maxVolume <= 0) return 0
        return (fraction.coerceIn(0f, 1f) * maxVolume).roundToInt().coerceIn(0, maxVolume)
    }

    fun nextAspectMode(current: AspectMode): AspectMode {
        val entries = AspectMode.entries
        val nextIdx = (entries.indexOf(current) + 1) % entries.size
        return entries[nextIdx]
    }

    fun clampZapTargetIndex(targetIndex: Int, queueSize: Int): Int {
        if (queueSize <= 0) return -1
        return targetIndex.coerceIn(0, queueSize - 1)
    }

    fun formatDurationMs(ms: Long): String {
        val totalSeconds = (ms.coerceAtLeast(0L)) / 1_000L
        val hours = totalSeconds / 3_600L
        val minutes = (totalSeconds % 3_600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            "%d:%02d:%02d".format(hours, minutes, seconds)
        } else {
            "%02d:%02d".format(minutes, seconds)
        }
    }

    fun errorMessageForCode(code: PlayerErrorCode): String = when (code) {
        PlayerErrorCode.CLEARTEXT_BLOCKED ->
            "Cleartext HTTP is disabled for this playlist. Enable Allow Cleartext HTTP in playlist settings."
        PlayerErrorCode.NETWORK_ERROR ->
            "Network connection failed while loading the stream."
        PlayerErrorCode.HTTP_UNAUTHORIZED ->
            "Provider rejected playback authorization."
        PlayerErrorCode.HTTP_NOT_FOUND ->
            "Stream is currently unavailable or not found."
        PlayerErrorCode.HTTP_SERVER_ERROR ->
            "Provider server error while starting playback."
        PlayerErrorCode.SOURCE_FORMAT_ERROR ->
            "Unsupported or malformed stream format."
        PlayerErrorCode.DECODER_ERROR ->
            "Media decoder error on this device."
        PlayerErrorCode.OFFLINE_CACHE_MISSING ->
            "Offline download cache entry is missing."
        PlayerErrorCode.HIDDEN_OR_LOCKED ->
            "Channel or category is hidden or locked."
        PlayerErrorCode.UNKNOWN ->
            "Playback error occurred."
    }
}
