package app.navi.sadatv.core.player

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Coroutine-backed sleep timer with graceful volume fade-out over the final seconds
 * followed by automatic playback pause and volume restoration.
 */
class SleepTimerManager(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val tickIntervalMs: Long = DEFAULT_TICK_INTERVAL_MS,
    private val fadeDurationMs: Long = DEFAULT_FADE_DURATION_MS,
    private val onVolumeMultiplierChanged: (Float) -> Unit,
    private val onTimerExpired: () -> Unit,
) {
    private val _state = MutableStateFlow(SleepTimerState())
    val state: StateFlow<SleepTimerState> = _state.asStateFlow()

    private var timerJob: Job? = null

    fun startMinutes(minutes: Int) {
        require(minutes > 0) { "Sleep timer duration must be positive" }
        startMillis(minutes.toLong() * 60_000L)
    }

    fun startMillis(durationMs: Long) {
        if (durationMs <= 0L) {
            cancel()
            return
        }

        timerJob?.cancel()
        val effectiveFadeMs = fadeDurationMs.coerceIn(0L, durationMs)
        val stepMs = tickIntervalMs.coerceAtLeast(50L)

        onVolumeMultiplierChanged(1.0f)
        _state.value = SleepTimerState(
            isActive = true,
            remainingMillis = durationMs,
            totalMillis = durationMs,
            isFadingOut = durationMs <= effectiveFadeMs && effectiveFadeMs > 0L,
            currentVolumeMultiplier = 1.0f,
        )

        timerJob = scope.launch {
            var remaining = durationMs
            while (remaining > 0L) {
                val waitMs = minOf(stepMs, remaining)
                delay(waitMs)
                remaining = (remaining - waitMs).coerceAtLeast(0L)

                val fading = effectiveFadeMs > 0L && remaining <= effectiveFadeMs
                val volumeMultiplier = if (fading && effectiveFadeMs > 0L) {
                    (remaining.toFloat() / effectiveFadeMs.toFloat()).coerceIn(0.0f, 1.0f)
                } else {
                    1.0f
                }

                onVolumeMultiplierChanged(volumeMultiplier)
                _state.value = SleepTimerState(
                    isActive = remaining > 0L,
                    remainingMillis = remaining,
                    totalMillis = durationMs,
                    isFadingOut = fading && remaining > 0L,
                    currentVolumeMultiplier = volumeMultiplier,
                )
            }

            onTimerExpired()
            onVolumeMultiplierChanged(1.0f)
            _state.value = SleepTimerState()
        }
    }

    fun cancel() {
        timerJob?.cancel()
        timerJob = null
        onVolumeMultiplierChanged(1.0f)
        _state.value = SleepTimerState()
    }

    fun release() {
        cancel()
    }

    companion object {
        const val DEFAULT_TICK_INTERVAL_MS = 500L
        const val DEFAULT_FADE_DURATION_MS = 10_000L
    }
}
