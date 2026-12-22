package dev.lusalhi.lumynoid.core

import java.net.URI

/**
 * Normalizes a provider base URL and rejects cleartext transport except for a local provider.
 * Local HTTP is retained for loopback model servers; every non-local provider must use HTTPS.
 */
fun normalizeProviderBaseUrl(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val normalized = if ("://" in trimmed) trimmed else "https://$trimmed"
    val uri = runCatching { URI(normalized) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase() ?: return null
    val host = uri.host?.trim()?.removePrefix("[")?.removeSuffix("]")?.lowercase()
    if (host.isNullOrEmpty()) return null
    return when {
        scheme == "https" -> normalized
        scheme == "http" && host in LOOPBACK_HOSTS -> normalized
        else -> null
    }
}

private val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "::1")
