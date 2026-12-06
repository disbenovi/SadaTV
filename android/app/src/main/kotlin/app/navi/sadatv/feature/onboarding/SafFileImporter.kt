package app.navi.sadatv.feature.onboarding

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID

data class CopiedTempFile(
    val path: String,
    val displayName: String,
)

/**
 * Streams a SAF document [Uri] into an app-private cache file on [Dispatchers.IO] with strict
 * byte caps so large M3U (<= 64 MiB) and XMLTV (<= 128 MiB) files never trigger JVM String/ByteArray OOMs.
 */
object SafFileImporter {

    const val MAX_M3U_BYTES: Long = 64L * 1024L * 1024L
    const val MAX_XMLTV_BYTES: Long = 128L * 1024L * 1024L
    private const val BUFFER_SIZE = 16 * 1024

    suspend fun copyUriToTempCache(
        context: Context,
        uri: Uri,
        maxBytes: Long,
        fallbackExtension: String,
    ): CopiedTempFile = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val displayName = resolveDisplayName(context, uri) ?: "import.$fallbackExtension"
        val safeExtension = displayName
            .substringAfterLast('.', fallbackExtension)
            .lowercase()
            .filter { it.isLetterOrDigit() }
            .ifBlank { fallbackExtension }

        val importsDir = File(context.cacheDir, "imports").apply { mkdirs() }
        val targetFile = File(importsDir, "${UUID.randomUUID()}.$safeExtension")

        try {
            val input = resolver.openInputStream(uri)
                ?: throw IOException("Unable to open selected file")
            input.use { stream ->
                FileOutputStream(targetFile).use { output ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    var total = 0L
                    while (true) {
                        val read = stream.read(buffer)
                        if (read <= 0) break
                        total += read
                        if (total > maxBytes) {
                            throw IOException("Selected file exceeds maximum allowed size")
                        }
                        output.write(buffer, 0, read)
                    }
                    output.flush()
                }
            }
            CopiedTempFile(
                path = targetFile.absolutePath,
                displayName = displayName,
            )
        } catch (t: Throwable) {
            targetFile.delete()
            throw t
        }
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx) else null
                } else {
                    null
                }
            }
        }.getOrNull()
    }
}
