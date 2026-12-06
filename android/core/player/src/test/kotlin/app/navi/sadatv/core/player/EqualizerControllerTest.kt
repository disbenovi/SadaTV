package app.navi.sadatv.core.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EqualizerControllerTest {

    @Test
    fun `attaches bands applies presets and clamps band levels and loudness boost`() {
        val fakeEffects = FakeAudioEffectsAdapter(bandCount = 5, minMb = -1500, maxMb = 1500)
        val persistedPresets = mutableListOf<String>()
        val eq = EqualizerController(
            effectsFactory = { fakeEffects },
            maxLoudnessBoostMb = 1500,
            onPresetPersisted = { persistedPresets += it },
        )

        eq.attachToAudioSession(99)
        assertTrue(eq.state.value.isAvailable)
        assertEquals(5, eq.state.value.bands.size)
        assertEquals("Flat", eq.state.value.presetName)

        eq.setEnabled(true)
        assertTrue(eq.state.value.isEnabled)
        assertTrue(fakeEffects.recordedEqEnabled)

        // Apply Voice Boost preset
        eq.applyPreset(EqualizerPreset.VOICE_BOOST)
        assertEquals("Voice Boost", eq.state.value.presetName)
        assertEquals(750, eq.state.value.loudnessBoostMb)
        assertEquals(750, fakeEffects.recordedLoudnessGainMb)
        assertTrue(fakeEffects.recordedLoudnessEnabled)
        assertEquals(listOf("Voice Boost"), persistedPresets)

        // Out-of-range band level clamps to [-1500, 1500] and switches preset to Custom
        eq.setBandLevel(0, -9999)
        eq.setBandLevel(4, 9999)
        assertEquals(-1500, eq.state.value.bands[0].levelMillibels)
        assertEquals(1500, eq.state.value.bands[4].levelMillibels)
        assertEquals(EqualizerController.CUSTOM_PRESET_NAME, eq.state.value.presetName)

        // Loudness boost clamps to [0, 1500]
        eq.setLoudnessBoost(5000)
        assertEquals(1500, eq.state.value.loudnessBoostMb)
        eq.setLoudnessBoost(-200)
        assertEquals(0, eq.state.value.loudnessBoostMb)
        assertFalse(fakeEffects.recordedLoudnessEnabled)

        eq.release()
        assertTrue(fakeEffects.released)
        assertFalse(eq.state.value.isAvailable)
    }

    @Test
    fun `falls back gracefully when audiofx throws RuntimeException`() {
        val failingCreationEq = EqualizerController(
            effectsFactory = { throw RuntimeException("AudioFX not supported on emulator") },
        )
        failingCreationEq.attachToAudioSession(101)
        assertFalse(failingCreationEq.state.value.isAvailable)
        assertFalse(failingCreationEq.state.value.isEnabled)

        val flakyAdapter = FakeAudioEffectsAdapter(bandCount = 10, failOnWrite = true)
        val runtimeFailEq = EqualizerController(effectsFactory = { flakyAdapter })
        runtimeFailEq.attachToAudioSession(102)
        // Initial Flat preset write fails -> safely degrades without throwing
        assertFalse(runtimeFailEq.state.value.isAvailable)
        assertTrue(flakyAdapter.released)
    }

    private class FakeAudioEffectsAdapter(
        private val bandCount: Int,
        private val minMb: Int = -1500,
        private val maxMb: Int = 1500,
        private val failOnWrite: Boolean = false,
    ) : AudioEffectsAdapter {
        private val levels = IntArray(bandCount)
        var recordedEqEnabled = false
        var recordedLoudnessGainMb = 0
        var recordedLoudnessEnabled = false
        var released = false

        override val numberOfBands: Int get() = bandCount
        override val minBandLevelMb: Int get() = minMb
        override val maxBandLevelMb: Int get() = maxMb

        override fun getCenterFreqHz(bandIndex: Int): Int = 60 * (1 shl bandIndex)
        override fun getBandLevelMb(bandIndex: Int): Int = levels[bandIndex]

        override fun setBandLevelMb(bandIndex: Int, levelMb: Int) {
            if (failOnWrite) throw RuntimeException("Hardware EQ failure")
            levels[bandIndex] = levelMb
        }

        override fun setEqualizerEnabled(enabled: Boolean) {
            if (failOnWrite) throw RuntimeException("Hardware EQ failure")
            recordedEqEnabled = enabled
        }

        override fun setLoudnessGainMb(gainMb: Int) {
            if (failOnWrite) throw RuntimeException("Loudness failure")
            recordedLoudnessGainMb = gainMb
        }

        override fun setLoudnessEnabled(enabled: Boolean) {
            if (failOnWrite) throw RuntimeException("Loudness failure")
            recordedLoudnessEnabled = enabled
        }

        override fun release() {
            released = true
        }
    }
}
