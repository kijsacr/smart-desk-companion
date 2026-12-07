package com.smartdesk.companion.shared

import java.security.MessageDigest

/**
 * Pure Kotlin models & validators for the Tailscale Share Hub and Clipboard sync.
 * Zero Android dependencies so all rules are covered by JVM unit tests.
 */
data class HubItem(
    val id: String,
    val name: String,
    val size: Long,
    val mime: String,
    val source: String, // "pc" or "phone"
    val createdAt: Long,
    val status: String  // "ready" or "uploading"
)

data class HubClipboardItem(
    val id: String,
    val text: String,
    val origin: String, // "pc" or "phone"
    val sha256: String,
    val createdAt: Long,
    val pinned: Boolean
)

enum class HubConnectionState {
    NOT_PAIRED,
    UNREACHABLE,
    CONNECTED
}

data class ParsedTailnetEndpoint(
    val host: String,
    val port: Int
) {
    val baseUrl: String get() = "http://$host:$port"
    val hostPort: String get() = "$host:$port"
}

/**
 * Strictly validates that a Share Hub endpoint belongs to Tailscale:
 * - IPv4 inside CGNAT 100.64.0.0/10 (100.64.0.0 .. 100.127.255.255), OR
 * - MagicDNS hostname ending in ".ts.net" (valid DNS labels only).
 *
 * Prevents any accidental cleartext traffic to LAN or public hosts.
 */
object TailnetAddressValidator {

    private val DNS_LABEL_REGEX = Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")

    fun isAllowedTailnetHost(rawHost: String): Boolean {
        val host = rawHost.trim().lowercase().trimEnd('.')
        if (host.isEmpty() || host.contains('/') || host.contains('@') || host.contains(' ')) {
            return false
        }
        if (isTailscaleIpv4(host)) {
            return true
        }
        if (host.endsWith(".ts.net")) {
            val labels = host.split('.')
            if (labels.size < 3) return false
            return labels.all { DNS_LABEL_REGEX.matches(it) }
        }
        return false
    }

    fun isTailscaleIpv4(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        val octets = IntArray(4)
        for (i in 0 until 4) {
            val p = parts[i]
            if (p.isEmpty() || p.length > 3 || !p.all { it.isDigit() }) return false
            val v = p.toIntOrNull() ?: return false
            if (v !in 0..255) return false
            octets[i] = v
        }
        // 100.64.0.0/10 => first octet == 100, second octet in 64..127
        return octets[0] == 100 && octets[1] in 64..127
    }

    /**
     * Parses user-supplied host:port or http://host:port (default port 8765).
     * Returns null if not a valid Tailscale address or port is out of range.
     */
    fun parseAndValidate(rawInput: String, defaultPort: Int = 8765): ParsedTailnetEndpoint? {
        var cleaned = rawInput.trim()
        if (cleaned.isEmpty()) return null
        if (cleaned.startsWith("http://", ignoreCase = true)) {
            cleaned = cleaned.substring(7)
        } else if (cleaned.startsWith("https://", ignoreCase = true)) {
            cleaned = cleaned.substring(8)
        }
        cleaned = cleaned.substringBefore('/').trim()
        if (cleaned.isEmpty() || cleaned.contains('@') || cleaned.contains('?')) return null

        val colonIdx = cleaned.lastIndexOf(':')
        val host: String
        val port: Int
        if (colonIdx > 0) {
            host = cleaned.substring(0, colonIdx).trim()
            port = cleaned.substring(colonIdx + 1).trim().toIntOrNull() ?: return null
        } else {
            host = cleaned
            port = defaultPort
        }
        if (port !in 1..65535) return null
        if (!isAllowedTailnetHost(host)) return null
        return ParsedTailnetEndpoint(host = host.lowercase(), port = port)
    }
}

/**
 * Pure clipboard filtering + SHA-256 echo-suppression logic shared & tested in JVM unit tests.
 */
object ClipboardSyncGuard {

    const val MAX_CLIPBOARD_BYTES: Int = 8 * 1024
    const val ECHO_SUPPRESS_WINDOW_MS: Long = 3_500L

    sealed class FilterDecision {
        data class Accept(val text: String, val sha256: String) : FilterDecision()
        data class Reject(val reason: RejectReason) : FilterDecision()
    }

    enum class RejectReason {
        EMPTY,
        SENSITIVE,
        TOO_LARGE,
        SUPPRESSED_ECHO,
        PERFORMANCE_MODE_ACTIVE
    }

    fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format("%02x", b))
        }
        return sb.toString()
    }

    class EchoSuppressor(private val windowMs: Long = ECHO_SUPPRESS_WINDOW_MS) {
        private val entries = LinkedHashMap<String, Long>()

        @Synchronized
        fun recordRemoteApplied(sha256: String, nowMs: Long) {
            prune(nowMs)
            entries[sha256] = nowMs + windowMs
        }

        @Synchronized
        fun isSuppressed(sha256: String, nowMs: Long): Boolean {
            prune(nowMs)
            val expiresAt = entries[sha256] ?: return false
            return expiresAt > nowMs
        }

        private fun prune(nowMs: Long) {
            val it = entries.entries.iterator()
            while (it.hasNext()) {
                if (it.next().value <= nowMs) it.remove()
            }
        }
    }

    fun evaluateOutgoing(
        rawText: String?,
        isSensitive: Boolean,
        isPerformanceModeActive: Boolean,
        echoSuppressor: EchoSuppressor,
        nowMs: Long
    ): FilterDecision {
        if (isPerformanceModeActive) {
            return FilterDecision.Reject(RejectReason.PERFORMANCE_MODE_ACTIVE)
        }
        if (isSensitive) {
            return FilterDecision.Reject(RejectReason.SENSITIVE)
        }
        if (rawText.isNullOrEmpty() || rawText.isBlank()) {
            return FilterDecision.Reject(RejectReason.EMPTY)
        }
        val bytes = rawText.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_CLIPBOARD_BYTES) {
            return FilterDecision.Reject(RejectReason.TOO_LARGE)
        }
        val sha = sha256Hex(rawText)
        if (echoSuppressor.isSuppressed(sha, nowMs)) {
            return FilterDecision.Reject(RejectReason.SUPPRESSED_ECHO)
        }
        return FilterDecision.Accept(text = rawText, sha256 = sha)
    }
}
