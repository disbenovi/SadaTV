package app.navi.sadatv.feature.downloads

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import uniffi.tivi_core.DownloadMediaKind
import uniffi.tivi_core.DownloadStatus
import uniffi.tivi_core.DownloadSyncRule
import uniffi.tivi_core.DownloadTaskItem
import uniffi.tivi_core.DvrJob
import uniffi.tivi_core.DvrStatus

@OptIn(ExperimentalCoroutinesApi::class)
class DownloadsDvrViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class FakeDownloadsDvrGateway : DownloadsDvrGateway {
        val downloads = mutableListOf(
            DownloadTaskItem(
                id = "dl-active",
                playlistId = "pl-1",
                streamId = "m-1",
                seriesId = null,
                title = "Active Movie",
                subtitle = null,
                kind = DownloadMediaKind.MOVIE,
                status = DownloadStatus.DOWNLOADING,
                bytesDownloaded = 50_000_000L,
                totalBytes = 100_000_000L,
                localUri = null,
                errorReason = null,
                createdAt = 100L,
                updatedAt = 100L,
            ),
            DownloadTaskItem(
                id = "dl-done",
                playlistId = "pl-1",
                streamId = "m-2",
                seriesId = null,
                title = "Offline Movie",
                subtitle = null,
                kind = DownloadMediaKind.MOVIE,
                status = DownloadStatus.COMPLETED,
                bytesDownloaded = 200_000_000L,
                totalBytes = 200_000_000L,
                localUri = "file:///tmp/movie.mp4",
                errorReason = null,
                createdAt = 90L,
                updatedAt = 95L,
            ),
        )
        val rules = mutableListOf(
            DownloadSyncRule(
                seriesId = "s-1",
                playlistId = "pl-1",
                seriesTitle = "Sci-Fi Show",
                enabled = true,
                keepUnwatchedCount = 3u,
                deleteWatched = true,
                wifiOnly = true,
                updatedAt = 100L,
            ),
        )
        val dvrJobs = mutableListOf(
            DvrJob(
                id = "dvr-1",
                playlistId = "pl-1",
                channelId = "ch-1",
                channelName = "Sports HD",
                programId = "p-1",
                title = "Big Match",
                startTs = 1_000L,
                endTs = 4_600L,
                status = DvrStatus.COMPLETED,
                bytesRecorded = 500_000_000L,
                localUri = "file:///tmp/dvr-1.ts",
                errorReason = null,
                createdAt = 1_000L,
            ),
        )
        val pausedIds = mutableListOf<String>()
        val cancelledDvrIds = mutableListOf<String>()

        override fun listDownloads(): List<DownloadTaskItem> = downloads.toList()
        override fun listSyncRules(): List<DownloadSyncRule> = rules.toList()
        override fun upsertSyncRule(rule: DownloadSyncRule) {
            rules.removeAll { it.seriesId == rule.seriesId }
            rules.add(rule)
        }
        override fun listDvrJobs(): List<DvrJob> = dvrJobs.toList()
        override fun readStorageSummary(): StorageSummaryUi = StorageSummaryUi(
            freeBytes = 10_000_000_000L,
            reserveBytes = 2_147_483_648L,
            downloadsBytes = 250_000_000L,
            dvrBytes = 500_000_000L,
        )
        override suspend fun pauseDownload(taskId: String) {
            pausedIds.add(taskId)
        }
        override suspend fun resumeDownload(taskId: String) = Unit
        override suspend fun deleteDownload(taskId: String) {
            downloads.removeAll { it.id == taskId }
        }
        override suspend fun runSeriesAutoSync(): Int = 2
        override suspend fun cancelDvr(jobId: String) {
            cancelledDvrIds.add(jobId)
        }
        override suspend fun deleteDvr(jobId: String) {
            dvrJobs.removeAll { it.id == jobId }
        }
    }

    @Test
    fun loadsDownloadsRulesDvrAndStorageSummary() = runTest {
        val gateway = FakeDownloadsDvrGateway()
        val vm = DownloadsDvrViewModel(
            gateway = gateway,
            liveDvrProgress = MutableStateFlow(emptyMap()),
            ioDispatcher = testDispatcher,
        )
        advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals(1, state.activeDownloads.size)
        assertEquals(1, state.completedDownloads.size)
        assertEquals(1, state.syncRules.size)
        assertEquals(1, state.dvrJobs.size)
        assertEquals(10_000_000_000L, state.storage.freeBytes)
    }

    @Test
    fun emitsPlayEffectsForCompletedDownloadAndDvr() = runTest {
        val gateway = FakeDownloadsDvrGateway()
        val vm = DownloadsDvrViewModel(
            gateway = gateway,
            liveDvrProgress = MutableStateFlow(emptyMap()),
            ioDispatcher = testDispatcher,
        )
        val effects = mutableListOf<DownloadsDvrEffect>()
        val collectJob = launch { vm.effects.collect { effects.add(it) } }
        advanceUntilIdle()

        vm.onAction(DownloadsDvrAction.PlayOfflineDownload(gateway.downloads[1]))
        vm.onAction(DownloadsDvrAction.PlayDvrRecording(gateway.dvrJobs[0]))
        vm.onAction(DownloadsDvrAction.PauseDownload("dl-active"))
        vm.onAction(DownloadsDvrAction.RunAutoSyncNow)
        advanceUntilIdle()

        assertTrue(effects.any { it is DownloadsDvrEffect.OpenOfflineDownload })
        assertTrue(effects.any { it is DownloadsDvrEffect.OpenDvrRecording })
        assertEquals(listOf("dl-active"), gateway.pausedIds)
        collectJob.cancel()
    }
}
