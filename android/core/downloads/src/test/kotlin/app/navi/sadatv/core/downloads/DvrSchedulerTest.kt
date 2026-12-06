package app.navi.sadatv.core.downloads

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.tivi_core.AppSettings
import uniffi.tivi_core.DvrJob
import uniffi.tivi_core.DvrScheduleResult
import uniffi.tivi_core.DvrStatus
import uniffi.tivi_core.ResolvedPlaybackSource
import uniffi.tivi_core.StreamKind
import java.io.File
import java.nio.file.Files

class DvrSchedulerTest {

    private class FakeDvrBridge(
        var settings: AppSettings = AppSettings(
            amoledBlack = false,
            storageReserveBytes = 2_147_483_648L,
            dvrMaxDurationSecs = 14_400L,
            bufferMinMs = 15_000,
            bufferMaxMs = 50_000,
            biometricLockEnabled = false,
            eqPreset = "Flat",
        ),
    ) : DvrEngineBridge {
        val jobs = mutableListOf<DvrJob>()
        val statusUpdates = mutableListOf<Pair<String, DvrStatus>>()
        val cancelledIds = mutableListOf<String>()
        var nextId = 1

        override fun scheduleDvrRecording(
            channelId: String,
            programId: String?,
            title: String,
            startTs: Long,
            endTs: Long,
            nowTs: Long,
        ): DvrScheduleResult {
            val job = DvrJob(
                id = "dvr-${nextId++}",
                playlistId = "pl-1",
                channelId = channelId,
                channelName = "Sports HD",
                programId = programId,
                title = title,
                startTs = startTs,
                endTs = endTs,
                status = DvrStatus.SCHEDULED,
                bytesRecorded = 0L,
                localUri = null,
                errorReason = null,
                createdAt = nowTs,
            )
            jobs.add(job)
            return DvrScheduleResult(job = job, conflicts = emptyList())
        }

        override fun startInstantDvr(
            channelId: String,
            title: String,
            nowTs: Long,
            maxDurationSecs: Long,
        ): DvrScheduleResult {
            val job = DvrJob(
                id = "dvr-${nextId++}",
                playlistId = "pl-1",
                channelId = channelId,
                channelName = "News HD",
                programId = null,
                title = title,
                startTs = nowTs,
                endTs = nowTs + maxDurationSecs,
                status = DvrStatus.RECORDING,
                bytesRecorded = 0L,
                localUri = null,
                errorReason = null,
                createdAt = nowTs,
            )
            jobs.add(job)
            return DvrScheduleResult(job = job, conflicts = emptyList())
        }

        override fun updateDvrStatus(
            jobId: String,
            status: DvrStatus,
            bytesRecorded: Long,
            localUri: String?,
            errorReason: String?,
        ) {
            statusUpdates.add(jobId to status)
            val idx = jobs.indexOfFirst { it.id == jobId }
            if (idx >= 0) {
                jobs[idx] = jobs[idx].copy(
                    status = status,
                    bytesRecorded = bytesRecorded,
                    localUri = localUri,
                    errorReason = errorReason,
                )
            }
        }

        override fun cancelDvrJob(jobId: String) {
            cancelledIds.add(jobId)
            updateDvrStatus(jobId, DvrStatus.CANCELLED, 0L, null, null)
        }

        override fun deleteDvrJob(jobId: String): String? {
            val existing = jobs.firstOrNull { it.id == jobId }
            jobs.removeAll { it.id == jobId }
            return existing?.localUri
        }

        override fun listDvrJobs(): List<DvrJob> = jobs.toList()

        override fun listPendingDvrAlarms(nowTs: Long): List<DvrJob> =
            jobs.filter { it.status == DvrStatus.SCHEDULED }

        override fun resolvePlaybackSource(
            streamId: String,
            kind: StreamKind,
            includeHidden: Boolean,
        ): ResolvedPlaybackSource = ResolvedPlaybackSource(
            streamId = streamId,
            playlistId = "pl-1",
            kind = kind,
            title = "Live Channel",
            uri = "https://example.com/live/1.m3u8",
            isLocalOffline = false,
            offlineCacheKey = null,
            userAgent = null,
            headersJson = null,
            allowCleartextHttp = false,
            resumePositionMs = 0L,
            durationMs = null,
        )

        override fun getAppSettings(): AppSettings = settings
    }

    private class FakeAlarmGateway : DvrAlarmGateway {
        val scheduledAlarms = mutableListOf<Pair<String, Long>>()
        val cancelledAlarms = mutableListOf<String>()
        val startedRecordings = mutableListOf<String>()
        val stoppedRecordings = mutableListOf<String>()

        override fun scheduleExactAlarm(jobId: String, triggerAtMillis: Long) {
            scheduledAlarms.add(jobId to triggerAtMillis)
        }

        override fun cancelAlarm(jobId: String) {
            cancelledAlarms.add(jobId)
        }

        override fun startRecording(jobId: String) {
            startedRecordings.add(jobId)
        }

        override fun stopRecording(jobId: String) {
            stoppedRecordings.add(jobId)
        }
    }

    @Test
    fun instantRecordingRejectsWhenBelowStorageReserve() {
        val tempDir = Files.createTempDirectory("dvr-test").toFile()
        val bridge = FakeDvrBridge()
        val gateway = FakeAlarmGateway()
        val guard = OfflineStorageGuard(
            targetDirectory = tempDir,
            spaceReader = StorageSpaceReader { 500_000_000L }, // 500 MB < 2 GiB reserve
        )
        val scheduler = DvrScheduler(bridge, gateway, guard, clockEpochSeconds = { 10_000L })

        val result = scheduler.startInstantRecording("ch-1", "Evening News")
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is InsufficientStorageException)
        assertTrue(gateway.startedRecordings.isEmpty())
        tempDir.deleteRecursively()
    }

    @Test
    fun scheduleProgramRecordingCapsAtFourHoursAndRegistersExactAlarm() {
        val tempDir = Files.createTempDirectory("dvr-test").toFile()
        val bridge = FakeDvrBridge()
        val gateway = FakeAlarmGateway()
        val guard = OfflineStorageGuard(
            targetDirectory = tempDir,
            spaceReader = StorageSpaceReader { 10_000_000_000L },
        )
        val scheduler = DvrScheduler(bridge, gateway, guard, clockEpochSeconds = { 10_000L })

        val result = scheduler.scheduleProgramRecording(
            channelId = "ch-1",
            programId = "prog-9",
            title = "Championship Final",
            startTs = 12_000L,
            endTs = 50_000L, // > 4h
        )
        assertTrue(result.isSuccess)
        val job = result.getOrThrow().job
        assertEquals(12_000L + 14_400L, job.endTs)
        assertEquals(listOf("dvr-1" to 12_000_000L), gateway.scheduledAlarms)
        assertTrue(gateway.startedRecordings.isEmpty())
        tempDir.deleteRecursively()
    }

    @Test
    fun reschedulePendingAlarmsHandlesFutureImmediateAndMissedWindows() {
        val tempDir = Files.createTempDirectory("dvr-test").toFile()
        val bridge = FakeDvrBridge()
        val gateway = FakeAlarmGateway()
        val guard = OfflineStorageGuard(
            targetDirectory = tempDir,
            spaceReader = StorageSpaceReader { 10_000_000_000L },
        )
        bridge.jobs.addAll(
            listOf(
                DvrJob("future", "pl-1", "ch-1", "Ch1", null, "Future", 20_000L, 23_600L, DvrStatus.SCHEDULED, 0L, null, null, 1_000L),
                DvrJob("now", "pl-1", "ch-1", "Ch1", null, "Live Now", 10_000L, 13_600L, DvrStatus.SCHEDULED, 0L, null, null, 1_000L),
                DvrJob("missed", "pl-1", "ch-1", "Ch1", null, "Missed", 5_000L, 8_000L, DvrStatus.SCHEDULED, 0L, null, null, 1_000L),
            ),
        )
        val scheduler = DvrScheduler(bridge, gateway, guard, clockEpochSeconds = { 10_000L })

        val rescheduled = scheduler.reschedulePendingAlarms()
        assertEquals(2, rescheduled)
        assertEquals(listOf("future" to 20_000_000L), gateway.scheduledAlarms)
        assertEquals(listOf("now"), gateway.startedRecordings)
        assertTrue(bridge.statusUpdates.contains("missed" to DvrStatus.FAILED))
        tempDir.deleteRecursively()
    }

    @Test
    fun deleteRecordingCancelsAlarmAndDeletesLocalFile() {
        val tempDir = Files.createTempDirectory("dvr-test").toFile()
        val tsFile = File(tempDir, "dvr-1.ts").apply { writeBytes(ByteArray(128)) }
        val bridge = FakeDvrBridge()
        bridge.jobs.add(
            DvrJob("dvr-1", "pl-1", "ch-1", "Ch1", null, "Clip", 100L, 200L, DvrStatus.COMPLETED, 128L, tsFile.toURI().toString(), null, 100L),
        )
        val gateway = FakeAlarmGateway()
        val guard = OfflineStorageGuard(tempDir, StorageSpaceReader { 10_000_000_000L })
        val scheduler = DvrScheduler(bridge, gateway, guard)

        val deleted = scheduler.deleteRecording("dvr-1").getOrThrow()
        assertTrue(deleted)
        assertFalse(tsFile.exists())
        assertEquals(listOf("dvr-1"), gateway.cancelledAlarms)
        assertEquals(listOf("dvr-1"), gateway.stoppedRecordings)
        tempDir.deleteRecursively()
    }

    @Test
    fun hlsHelpersDetectAndResolveRelativeVariantUrls() {
        assertTrue(DvrRecordingService.isHlsStream("https://cdn.example.com/live/stream.m3u8?token=abc"))
        assertFalse(DvrRecordingService.isHlsStream("https://cdn.example.com/live/101.ts"))
        val variant = DvrRecordingService.findFirstVariantUrl(
            "https://cdn.example.com/hls/master.m3u8",
            listOf(
                "#EXTM3U",
                "#EXT-X-STREAM-INF:BANDWIDTH=4000000",
                "1080p/index.m3u8",
            ),
        )
        assertEquals("https://cdn.example.com/hls/1080p/index.m3u8", variant)
    }
}
