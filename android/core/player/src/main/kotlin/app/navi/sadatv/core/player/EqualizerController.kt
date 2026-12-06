package app.navi.sadatv.core.player

import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.math.roundToInt

/**
 * Abstraction over Android hardware AudioFX (`Equalizer` + `LoudnessEnhancer`)
 * allowing deterministic JVM unit testing of clamping, presets, and RuntimeException fallback.
 */
interface AudioEffectsAdapter {
    val numberOfBands: Int
    val minBandLevelMb: Int
    val maxBandLevelMb: Int

    fun getCenterFreqHz(bandIndex: Int): Int
    fun getBandLevelMb(bandIndex: Int): Int
    fun setBandLevelMb(bandIndex: Int, levelMb: Int)
    fun setEqualizerEnabled(enabled: Boolean)
    fun setLoudnessGainMb(gainMb: Int)
    fun setLoudnessEnabled(enabled: Boolean)
    fun release()
}

fun interface AudioEffectsFactory {
    fun create(audioSessionId: Int): AudioEffectsAdapter?
}

internal class AndroidAudioEffectsAdapter(
    audioSessionId: Int,
) : AudioEffectsAdapter {
    private val equalizer: Equalizer = Equalizer(0, audioSessionId)
    private var loudnessEnhancer: LoudnessEnhancer? = runCatching {
        LoudnessEnhancer(audioSessionId)
    }.getOrNull()

    override val numberOfBands: Int = equalizer.numberOfBands.toInt().coerceAtLeast(0)
    override val minBandLevelMb: Int
    override val maxBandLevelMb: Int

    init {
        val range = equalizer.bandLevelRange
        val minVal = range.getOrNull(0)?.toInt() ?: -1500
        val maxVal = range.getOrNull(1)?.toInt() ?: 1500
        minBandLevelMb = minOf(minVal, maxVal)
        maxBandLevelMb = maxOf(minVal, maxVal)
    }

    override fun getCenterFreqHz(bandIndex: Int): Int {
        return (equalizer.getCenterFreq(bandIndex.toShort()) / 1000).coerceAtLeast(0)
    }

    override fun getBandLevelMb(bandIndex: Int): Int {
        return equalizer.getBandLevel(bandIndex.toShort()).toInt()
    }

    override fun setBandLevelMb(bandIndex: Int, levelMb: Int) {
        val clamped = levelMb.coerceIn(minBandLevelMb, maxBandLevelMb)
        equalizer.setBandLevel(bandIndex.toShort(), clamped.toShort())
    }

    override fun setEqualizerEnabled(enabled: Boolean) {
        equalizer.enabled = enabled
    }

    override fun setLoudnessGainMb(gainMb: Int) {
        loudnessEnhancer?.setTargetGain(gainMb.coerceAtLeast(0))
    }

    override fun setLoudnessEnabled(enabled: Boolean) {
        loudnessEnhancer?.enabled = enabled
    }

    override fun release() {
        runCatching { loudnessEnhancer?.release() }
        loudnessEnhancer = null
        runCatching { equalizer.release() }
    }
}

/**
 * Hardware 5/10-band [Equalizer] and Dialogue Boost ([LoudnessEnhancer]) controller
 * bound to the active player `audioSessionId` with safe [RuntimeException] fallback.
 */
class EqualizerController(
    private val effectsFactory: AudioEffectsFactory = AudioEffectsFactory { sessionId ->
        AndroidAudioEffectsAdapter(sessionId)
    },
    private val maxLoudnessBoostMb: Int = DEFAULT_MAX_LOUDNESS_BOOST_MB,
    private val onPresetPersisted: ((String) -> Unit)? = null,
) {
    private val lock = Any()
    private var adapter: AudioEffectsAdapter? = null
    private var boundAudioSessionId: Int = 0
    private var pendingCustomLevelsMb: List<Int>? = null

    private val _state = MutableStateFlow(
        EqualizerState(maxLoudnessBoostMb = maxLoudnessBoostMb),
    )
    val state: StateFlow<EqualizerState> = _state.asStateFlow()

    fun attachToAudioSession(audioSessionId: Int) {
        synchronized(lock) {
            if (audioSessionId <= 0) {
                releaseLocked()
                return
            }
            if (audioSessionId == boundAudioSessionId && adapter != null) {
                return
            }

            releaseLocked()
            val newAdapter = try {
                effectsFactory.create(audioSessionId)
            } catch (_: RuntimeException) {
                null
            } catch (_: LinkageError) {
                null
            }

            if (newAdapter == null) {
                boundAudioSessionId = 0
                _state.update {
                    it.copy(
                        isAvailable = false,
                        isEnabled = false,
                        bands = emptyList(),
                    )
                }
                return
            }

            adapter = newAdapter
            boundAudioSessionId = audioSessionId

            try {
                val bandCount = newAdapter.numberOfBands.coerceAtLeast(0)
                val minMb = newAdapter.minBandLevelMb
                val maxMb = newAdapter.maxBandLevelMb
                val current = _state.value

                val initialBands = (0 until bandCount).map { idx ->
                    EqualizerBandState(
                        bandIndex = idx,
                        centerFreqHz = newAdapter.getCenterFreqHz(idx),
                        levelMillibels = newAdapter.getBandLevelMb(idx).coerceIn(minMb, maxMb),
                        minLevelMillibels = minMb,
                        maxLevelMillibels = maxMb,
                    )
                }

                _state.update {
                    it.copy(
                        isAvailable = bandCount > 0,
                        bands = initialBands,
                        maxLoudnessBoostMb = maxLoudnessBoostMb,
                    )
                }

                val preset = EqualizerPreset.fromName(current.presetName)
                val custom = pendingCustomLevelsMb
                if (preset != null) {
                    applyPresetLocked(preset, persist = false)
                } else if (custom != null && custom.size == bandCount) {
                    custom.forEachIndexed { idx, level ->
                        newAdapter.setBandLevelMb(idx, level.coerceIn(minMb, maxMb))
                    }
                    refreshBandLevelsLocked(newAdapter)
                }

                newAdapter.setEqualizerEnabled(current.isEnabled)
                newAdapter.setLoudnessGainMb(current.loudnessBoostMb.coerceIn(0, maxLoudnessBoostMb))
                newAdapter.setLoudnessEnabled(current.isEnabled && current.loudnessBoostMb > 0)
            } catch (_: RuntimeException) {
                handleHardwareFailureLocked()
            }
        }
    }

    fun setEnabled(enabled: Boolean) {
        synchronized(lock) {
            val activeAdapter = adapter
            if (activeAdapter == null || !_state.value.isAvailable) {
                _state.update { it.copy(isEnabled = false) }
                return
            }
            try {
                activeAdapter.setEqualizerEnabled(enabled)
                val boost = _state.value.loudnessBoostMb
                activeAdapter.setLoudnessEnabled(enabled && boost > 0)
                _state.update { it.copy(isEnabled = enabled) }
            } catch (_: RuntimeException) {
                handleHardwareFailureLocked()
            }
        }
    }

    fun applyPreset(presetName: String) {
        val preset = EqualizerPreset.fromName(presetName) ?: EqualizerPreset.FLAT
        applyPreset(preset)
    }

    fun applyPreset(preset: EqualizerPreset) {
        synchronized(lock) {
            pendingCustomLevelsMb = null
            _state.update {
                it.copy(
                    presetName = preset.presetName,
                    loudnessBoostMb = preset.defaultLoudnessBoostMb.coerceIn(0, maxLoudnessBoostMb),
                )
            }
            applyPresetLocked(preset, persist = true)
        }
    }

    fun setBandLevel(bandIndex: Int, levelMillibels: Int) {
        synchronized(lock) {
            val current = _state.value
            if (bandIndex !in current.bands.indices) return
            val band = current.bands[bandIndex]
            val clamped = levelMillibels.coerceIn(band.minLevelMillibels, band.maxLevelMillibels)

            val activeAdapter = adapter
            if (activeAdapter != null && current.isAvailable) {
                try {
                    activeAdapter.setBandLevelMb(bandIndex, clamped)
                    if (!current.isEnabled) {
                        activeAdapter.setEqualizerEnabled(true)
                    }
                } catch (_: RuntimeException) {
                    handleHardwareFailureLocked()
                    return
                }
            }

            val updatedBands = current.bands.mapIndexed { idx, item ->
                if (idx == bandIndex) item.copy(levelMillibels = clamped) else item
            }
            pendingCustomLevelsMb = updatedBands.map { it.levelMillibels }
            _state.update {
                it.copy(
                    isEnabled = if (activeAdapter != null && it.isAvailable) true else it.isEnabled,
                    presetName = CUSTOM_PRESET_NAME,
                    bands = updatedBands,
                )
            }
            onPresetPersisted?.invoke(CUSTOM_PRESET_NAME)
        }
    }

    fun setLoudnessBoost(boostMillibels: Int) {
        synchronized(lock) {
            val clamped = boostMillibels.coerceIn(0, maxLoudnessBoostMb)
            val activeAdapter = adapter
            if (activeAdapter != null && _state.value.isAvailable) {
                try {
                    activeAdapter.setLoudnessGainMb(clamped)
                    activeAdapter.setLoudnessEnabled(_state.value.isEnabled && clamped > 0)
                } catch (_: RuntimeException) {
                    handleHardwareFailureLocked()
                    return
                }
            }
            _state.update { it.copy(loudnessBoostMb = clamped) }
        }
    }

    fun release() {
        synchronized(lock) {
            releaseLocked()
        }
    }

    private fun applyPresetLocked(preset: EqualizerPreset, persist: Boolean) {
        val activeAdapter = adapter
        val current = _state.value
        val boost = preset.defaultLoudnessBoostMb.coerceIn(0, maxLoudnessBoostMb)

        if (activeAdapter != null && current.isAvailable && current.bands.isNotEmpty()) {
            try {
                val bandCount = current.bands.size
                val minMb = current.bands.first().minLevelMillibels
                val maxMb = current.bands.first().maxLevelMillibels
                val maxAbs = maxOf(kotlin.math.abs(minMb), kotlin.math.abs(maxMb))

                val updatedBands = current.bands.mapIndexed { idx, band ->
                    val weight = interpolateWeight(preset.bandWeights, idx, bandCount)
                    val target = (weight * maxAbs).roundToInt().coerceIn(minMb, maxMb)
                    activeAdapter.setBandLevelMb(idx, target)
                    band.copy(levelMillibels = target)
                }
                activeAdapter.setLoudnessGainMb(boost)
                activeAdapter.setLoudnessEnabled(current.isEnabled && boost > 0)

                _state.update {
                    it.copy(
                        presetName = preset.presetName,
                        bands = updatedBands,
                        loudnessBoostMb = boost,
                    )
                }
            } catch (_: RuntimeException) {
                handleHardwareFailureLocked()
                return
            }
        } else {
            _state.update {
                it.copy(
                    presetName = preset.presetName,
                    loudnessBoostMb = boost,
                )
            }
        }

        if (persist) {
            onPresetPersisted?.invoke(preset.presetName)
        }
    }

    private fun refreshBandLevelsLocked(activeAdapter: AudioEffectsAdapter) {
        val updatedBands = _state.value.bands.map { band ->
            val level = activeAdapter.getBandLevelMb(band.bandIndex)
                .coerceIn(band.minLevelMillibels, band.maxLevelMillibels)
            band.copy(levelMillibels = level)
        }
        _state.update { it.copy(bands = updatedBands) }
    }

    private fun releaseLocked() {
        try {
            adapter?.release()
        } catch (_: RuntimeException) {
            // Safe ignore during teardown
        } finally {
            adapter = null
            boundAudioSessionId = 0
            _state.update {
                it.copy(
                    isAvailable = false,
                    isEnabled = false,
                    bands = emptyList(),
                )
            }
        }
    }

    private fun handleHardwareFailureLocked() {
        runCatching { adapter?.release() }
        adapter = null
        boundAudioSessionId = 0
        _state.update {
            it.copy(
                isAvailable = false,
                isEnabled = false,
                bands = emptyList(),
            )
        }
    }

    companion object {
        const val CUSTOM_PRESET_NAME = "Custom"
        const val DEFAULT_MAX_LOUDNESS_BOOST_MB = 1500

        internal fun interpolateWeight(weights: List<Float>, bandIndex: Int, bandCount: Int): Float {
            if (weights.isEmpty() || bandCount <= 0) return 0f
            if (bandCount == 1 || weights.size == 1) return weights.first()
            val pos = bandIndex.toFloat() * (weights.size - 1) / (bandCount - 1).toFloat()
            val low = pos.toInt().coerceIn(0, weights.lastIndex)
            val high = (low + 1).coerceIn(0, weights.lastIndex)
            val frac = pos - low
            return weights[low] + (weights[high] - weights[low]) * frac
        }
    }
}
