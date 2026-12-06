package app.navi.sadatv.core

import uniffi.tivi_core.TiviException

/**
 * Sanitizes exception messages before displaying in UI banners or notifications so
 * provider URLs, credentials, tokens, MAC addresses, and query parameters never leak.
 */
object ErrorSanitizer {

    private const val MAX_REASON_LEN = 180
    private val URL_REGEX = Regex("""(?i)(https?|rtsps?|rtmp)://[^\s'"()\[\]<>]+""")
    private val USERINFO_REGEX = Regex("""[^\s/@:]+:[^\s/@]+@([^\s]+)""")
    private val KV_SECRET_REGEX = Regex(
        """(?i)\b(username|password|pass|pwd|access_token|token|auth|api_key|key|mac|sid)=([^&\s;,'"\)\]]+)""",
    )

    fun sanitizeRaw(raw: String?): String {
        if (raw.isNullOrBlank()) return "Unexpected error"
        val withoutUrls = URL_REGEX.replace(raw, "[redacted-url]")
        val withoutAuth = USERINFO_REGEX.replace(withoutUrls) { m -> "[redacted-auth]@{$1}".replace("{$1}", m.groupValues[1]) }
        val withoutKv = KV_SECRET_REGEX.replace(withoutAuth) { m -> "${m.groupValues[1]}=[redacted]" }
        val collapsed = withoutKv.replace(Regex("""\s+"""), " ").trim()
        if (collapsed.isEmpty()) return "Unexpected error"
        return if (collapsed.length <= MAX_REASON_LEN) {
            collapsed
        } else {
            collapsed.take(MAX_REASON_LEN - 3) + "..."
        }
    }

    fun toUserMessage(throwable: Throwable): String {
        return when (throwable) {
            is TiviException.HttpStatus ->
                "Server returned HTTP ${throwable.statusCode}. Check provider status and credentials."
            is TiviException.Network ->
                "Connection error: ${sanitizeRaw(throwable.reason)}"
            is TiviException.CleartextBlocked ->
                "Cleartext HTTP is blocked for this playlist. Enable Allow Cleartext HTTP or use HTTPS."
            is TiviException.Parse ->
                "Could not parse playlist or guide data: ${sanitizeRaw(throwable.reason)}"
            is TiviException.PayloadTooLarge ->
                "File or response exceeds the maximum supported safety limit."
            is TiviException.Storage ->
                "Local storage error: ${sanitizeRaw(throwable.reason)}"
            is TiviException.Crypto ->
                "Secure vault decryption failed."
            is TiviException.Unauthorized ->
                "Authentication failed. Verify your credentials or PIN."
            is TiviException.NotFound ->
                "Requested playlist or item was not found."
            is TiviException.InvalidInput ->
                sanitizeRaw(throwable.reason)
            else ->
                "Operation failed: ${sanitizeRaw(throwable.message)}"
        }
    }
}
