package app.navi.sadatv.core.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.tivi_core.StreamKind

@OptIn(ExperimentalCoroutinesApi::class)
class MultiViewControllerTest {

    @Test
    fun `enforces max 4 slots and never creates a 5th decoder`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engine = FakePlaybackEngineBridge(
            sources = (1..5).associate { i ->
                "ch-$i" to testSource("ch-$i", StreamKind.LIVE, "https://cdn.example.com/$i.m3u8")
            },
        )
        val backendFactory = RecordingPlayerBackendFactory()
        val multiView = MultiViewController(
            engineBridge = engine,
            backendFactory = backendFactory,
            scope = backgroundScope,
            ioDispatcher = dispatcher,
        )

        repeat(4) { idx ->
            val added = multiView.addChannelSlot(testLiveChannel("ch-${idx + 1}", "Channel ${idx + 1}"))
            assertNotNull(added)
        }
        advanceUntilIdle()

        assertEquals(4, multiView.state.value.slots.size)
        assertTrue(multiView.state.value.isAtCapacity)
        assertEquals(4, backendFactory.backends.size)

        val fifth = multiView.addChannelSlot(testLiveChannel("ch-5", "Channel 5"))
        advanceUntilIdle()
        assertNull(fifth)
        assertEquals(4, multiView.state.value.slots.size)
        assertEquals(4, backendFactory.backends.size)

        multiView.closeAll()
        assertTrue(backendFactory.backends.all { it.released })
    }

    @Test
    fun `strictly maintains at most one unmuted slot across add focus swap and remove`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engine = FakePlaybackEngineBridge(
            sources = (1..4).associate { i ->
                "ch-$i" to testSource("ch-$i", StreamKind.LIVE, "https://cdn.example.com/$i.m3u8")
            },
        )
        val backendFactory = RecordingPlayerBackendFactory()
        val multiView = MultiViewController(
            engineBridge = engine,
            backendFactory = backendFactory,
            scope = backgroundScope,
            ioDispatcher = dispatcher,
        )

        fun assertAtMostOneUnmuted() {
            val activeBackends = backendFactory.backends.filter { !it.released }
            val unmutedBackends = activeBackends.count { it.volume > 0.0f }
            val unmutedUi = multiView.state.value.slots.count { !it.isMuted }
            assertTrue("Expected <= 1 unmuted backend, got $unmutedBackends", unmutedBackends <= 1)
            assertTrue("Expected <= 1 unmuted UI slot, got $unmutedUi", unmutedUi <= 1)
            assertEquals(unmutedBackends, unmutedUi)
        }

        val s1 = multiView.addChannelSlot(testLiveChannel("ch-1", "Ch 1"))!!
        assertAtMostOneUnmuted()
        assertEquals(s1.slotId, multiView.state.value.activeAudioSlotId)

        val s2 = multiView.addChannelSlot(testLiveChannel("ch-2", "Ch 2"))!!
        assertAtMostOneUnmuted()
        assertEquals(s1.slotId, multiView.state.value.activeAudioSlotId)

        val s3 = multiView.addChannelSlot(testLiveChannel("ch-3", "Ch 3"), focusAudio = true)!!
        assertAtMostOneUnmuted()
        assertEquals(s3.slotId, multiView.state.value.activeAudioSlotId)

        val s4 = multiView.addChannelSlot(testLiveChannel("ch-4", "Ch 4"))!!
        advanceUntilIdle()
        assertAtMostOneUnmuted()
        assertEquals(s3.slotId, multiView.state.value.activeAudioSlotId)

        // Focus swap to slot 2
        multiView.focusSlotAudio(s2.slotId)
        assertAtMostOneUnmuted()
        assertEquals(s2.slotId, multiView.state.value.activeAudioSlotId)
        assertEquals(1.0f, backendFactory.backends[1].volume, 0.001f)
        assertEquals(0.0f, backendFactory.backends[2].volume, 0.001f)

        // Swap slot order without releasing decoders
        assertTrue(multiView.swapSlots(s1.slotId, s4.slotId))
        assertAtMostOneUnmuted()
        assertEquals(s4.slotId, multiView.state.value.slots[0].slotId)
        assertEquals(s1.slotId, multiView.state.value.slots[3].slotId)
        assertTrue(backendFactory.backends.none { it.released })

        // Removing the unmuted slot releases its decoder immediately and promotes a remaining slot
        multiView.removeSlot(s2.slotId)
        assertTrue(backendFactory.backends[1].released)
        assertAtMostOneUnmuted()
        assertEquals(3, multiView.state.value.slots.size)
        assertNotNull(multiView.state.value.activeAudioSlotId)

        // Mute all leaves 0 unmuted (<= 1 invariant holds)
        multiView.muteAll()
        assertAtMostOneUnmuted()
        assertNull(multiView.state.value.activeAudioSlotId)

        multiView.release()
        assertTrue(backendFactory.backends.all { it.released })
    }

    @Test
    fun `promoteToFullscreen releases all multiview decoders and starts primary controller`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engine = FakePlaybackEngineBridge(
            sources = mapOf(
                "ch-1" to testSource("ch-1", StreamKind.LIVE, "https://cdn.example.com/1.m3u8"),
                "ch-2" to testSource("ch-2", StreamKind.LIVE, "https://cdn.example.com/2.m3u8"),
            ),
        )
        val mvFactory = RecordingPlayerBackendFactory()
        val mainFactory = RecordingPlayerBackendFactory()
        val mvScope = CoroutineScope(SupervisorJob() + dispatcher)
        val multiView = MultiViewController(
            engineBridge = engine,
            backendFactory = mvFactory,
            scope = mvScope,
            ioDispatcher = dispatcher,
        )
        val primary = PlayerController(
            engineBridge = engine,
            backendFactory = mainFactory,
            scope = mvScope,
            ioDispatcher = dispatcher,
            equalizerController = EqualizerController(effectsFactory = { null }),
        )

        multiView.addChannelSlot(testLiveChannel("ch-1", "Ch 1"))
        val slot2 = multiView.addChannelSlot(testLiveChannel("ch-2", "Ch 2"))!!
        advanceUntilIdle()

        val promoted = multiView.promoteToFullscreen(slot2.slotId, primary)
        advanceUntilIdle()

        assertTrue(promoted)
        assertTrue(multiView.state.value.slots.isEmpty())
        assertTrue(mvFactory.backends.all { it.released })
        assertTrue(primary.uiState.value.isFullscreen)
        assertEquals("ch-2", primary.uiState.value.active?.streamId)
        assertFalse(mainFactory.backends.single().released)

        primary.release()
        mvScope.cancel()
    }
}
