package app.navi.sadatv.core.player

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SleepTimerManagerTest {

    @Test
    fun `countdown fades volume over final seconds pauses playback and restores volume`() = runTest {
        val observedVolumes = mutableListOf<Float>()
        var expiredCount = 0

        val manager = SleepTimerManager(
            scope = backgroundScope,
            tickIntervalMs = 1_000L,
            fadeDurationMs = 5_000L,
            onVolumeMultiplierChanged = { observedVolumes += it },
            onTimerExpired = { expiredCount++ },
        )

        manager.startMillis(10_000L)
        runCurrent()
        assertTrue(manager.state.value.isActive)
        assertEquals(10_000L, manager.state.value.remainingMillis)
        assertFalse(manager.state.value.isFadingOut)
        assertEquals(1.0f, manager.state.value.currentVolumeMultiplier, 0.001f)

        // First 4 seconds: full volume
        advanceTimeBy(4_000L)
        runCurrent()
        assertEquals(6_000L, manager.state.value.remainingMillis)
        assertFalse(manager.state.value.isFadingOut)
        assertEquals(1.0f, observedVolumes.last(), 0.001f)

        // Enter fade window (remaining = 3s of 5s -> 0.6)
        advanceTimeBy(3_000L)
        runCurrent()
        assertEquals(3_000L, manager.state.value.remainingMillis)
        assertTrue(manager.state.value.isFadingOut)
        assertEquals(0.6f, manager.state.value.currentVolumeMultiplier, 0.001f)
        assertEquals(0.6f, observedVolumes.last(), 0.001f)

        // Complete countdown -> triggers pause and restores volume to 1.0f
        advanceTimeBy(3_000L)
        runCurrent()
        assertEquals(1, expiredCount)
        assertFalse(manager.state.value.isActive)
        assertEquals(0L, manager.state.value.remainingMillis)
        assertEquals(1.0f, observedVolumes.last(), 0.001f)
        assertTrue(observedVolumes.any { it in 0.01f..0.99f })
    }

    @Test
    fun `cancel stops countdown prevents pause and restores full volume`() = runTest {
        val observedVolumes = mutableListOf<Float>()
        var expiredCount = 0

        val manager = SleepTimerManager(
            scope = backgroundScope,
            tickIntervalMs = 500L,
            fadeDurationMs = 4_000L,
            onVolumeMultiplierChanged = { observedVolumes += it },
            onTimerExpired = { expiredCount++ },
        )

        manager.startMillis(5_000L)
        advanceTimeBy(3_000L)
        runCurrent()
        assertTrue(manager.state.value.isFadingOut)
        assertTrue(observedVolumes.last() < 1.0f)

        manager.cancel()
        assertFalse(manager.state.value.isActive)
        assertEquals(1.0f, observedVolumes.last(), 0.001f)

        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(0, expiredCount)
    }
}
