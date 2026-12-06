package app.navi.sadatv.core.downloads

import android.os.StatFs
import uniffi.tivi_core.TiviEngineInterface
import java.io.File
import java.io.IOException
import java.util.Locale

/**
 * Abstraction over filesystem free-space inspection so [OfflineStorageGuard]
 * can be unit-tested deterministically without Android framework `StatFs`.
 */
fun interface StorageSpaceReader {
    fun availableBytes(directory: File): Long
}

/**
 * Default [StorageSpaceReader] backed by [android.os.StatFs].
 */
class StatFsStorageSpaceReader : StorageSpaceReader {
    override fun availableBytes(directory: File): Long {
        val existing = resolveExistingDirectory(directory) ?: return 0L
        return runCatching {
            StatFs(existing.absolutePath).availableBytes
        }.getOrDefault(0L)
    }

    private fun resolveExistingDirectory(target: File): File? {
        if (target.exists()) return target
        target.mkdirs()
        if (target.exists()) return target
        var cursor: File? = target.parentFile
        while (cursor != null) {
            if (cursor.exists()) return cursor
            cursor = cursor.parentFile
        }
        return null
    }
}

/**
 * Outcome of an [OfflineStorageGuard] check.
 */
data class StorageCheckResult(
    val allowed: Boolean,
    val availableBytes: Long,
    val requiredReserveBytes: Long,
    val message: String,
)

/**
 * Thrown when free disk space is below the configured storage reserve floor.
 */
class InsufficientStorageException(
    message: String,
) : IOException(message)

/**
 * Enforces a configurable minimum free-space reserve (default 2 GiB) before
 * starting or continuing offline VOD downloads and DVR captures.
 */
class OfflineStorageGuard(
    private val targetDirectory: File,
    private val spaceReader: StorageSpaceReader = StatFsStorageSpaceReader(),
    private val defaultReserveBytes: Long = DEFAULT_RESERVE_BYTES,
) {
    fun checkStorage(
        reserveBytes: Long = defaultReserveBytes,
        additionalRequiredBytes: Long = 0L,
    ): StorageCheckResult {
        val safeReserve = reserveBytes.coerceAtLeast(0L)
        val safeAdditional = additionalRequiredBytes.coerceAtLeast(0L)
        val available = spaceReader.availableBytes(targetDirectory).coerceAtLeast(0L)
        val projectedAvailable = if (safeAdditional <= available) {
            available - safeAdditional
        } else {
            -1L
        }
        val allowed = available >= safeReserve && projectedAvailable >= safeReserve

        val message = if (allowed) {
            "Storage OK (${formatBytes(available)} free, ${formatBytes(safeReserve)} reserve)"
        } else {
            "Insufficient storage: ${formatBytes(available)} free, requires ${formatBytes(safeReserve)} reserve"
        }

        return StorageCheckResult(
            allowed = allowed,
            availableBytes = available,
            requiredReserveBytes = safeReserve,
            message = message,
        )
    }

    fun checkForEngine(
        engine: TiviEngineInterface?,
        additionalRequiredBytes: Long = 0L,
    ): StorageCheckResult {
        val reserveBytes = runCatching {
            engine?.getAppSettings()?.storageReserveBytes
        }.getOrNull() ?: defaultReserveBytes
        return checkStorage(
            reserveBytes = reserveBytes,
            additionalRequiredBytes = additionalRequiredBytes,
        )
    }

    companion object {
        const val DEFAULT_RESERVE_BYTES: Long = 2_147_483_648L // 2 GiB

        fun formatBytes(bytes: Long): String {
            val safe = bytes.coerceAtLeast(0L)
            return when {
                safe >= 1_073_741_824L -> String.format(Locale.US, "%.2f GiB", safe / 1_073_741_824.0)
                safe >= 1_048_576L -> String.format(Locale.US, "%.1f MiB", safe / 1_048_576.0)
                safe >= 1_024L -> String.format(Locale.US, "%.1f KiB", safe / 1_024.0)
                else -> "$safe B"
            }
        }
    }
}
