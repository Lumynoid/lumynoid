package dev.lusalhi.lumynoid.core

import java.net.URI

/**
 * Normalizes a provider base URL. HTTP is kept only for a model server on this device; every other provider must use HTTPS.
 * The hosts match the ones `network_security_config.xml` allows over HTTP, so Android does not block an accepted address.
 */
fun normalizeProviderBaseUrl(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val normalized = if ("://" in trimmed) trimmed else "https://$trimmed"
    val uri = runCatching { URI(normalized) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase() ?: return null
    val host = uri.host?.lowercase()
    if (host.isNullOrEmpty()) return null
    return when {
        scheme == "https" -> normalized
        scheme == "http" && host in LOOPBACK_HOSTS -> normalized
        else -> null
    }
}

private val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1")
