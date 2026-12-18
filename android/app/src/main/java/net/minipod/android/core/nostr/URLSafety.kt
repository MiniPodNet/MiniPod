package net.minipod.android.core.nostr

import java.net.URI

/**
 * URLs in Nostr events and profiles are written by strangers. Only public HTTPS addresses are
 * fetched, so a post can't make the app probe the user's local network or read local files.
 * Mirrors iOS `URLSafety`.
 */
object URLSafety {
    fun isPublicHttps(raw: String): Boolean {
        val uri = runCatching { URI(raw.trim()) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        val host = uri.host?.lowercase()?.takeIf { it.isNotEmpty() } ?: return false
        return !isPrivateHost(host)
    }

    /** The trimmed URL if it's a public HTTPS address, otherwise null. */
    fun publicHttps(raw: String): String? = raw.trim().takeIf { isPublicHttps(it) }

    private fun isPrivateHost(rawHost: String): Boolean {
        val host = rawHost.trim('[', ']', '.')
        if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) return true

        if (host.contains(':')) {
            return host == "::1" || host == "::" || host.startsWith("fc") || host.startsWith("fd") ||
                host.startsWith("fe8") || host.startsWith("fe9") || host.startsWith("fea") ||
                host.startsWith("feb") || host.startsWith("::ffff:")
        }

        val octets = host.split('.').map { it.toIntOrNull() }
        if (octets.size != 4 || octets[0] == null || octets[1] == null) {
            // An all-numeric host that isn't a dotted quad (e.g. 2130706433) can still reach
            // a loopback address, so it isn't treated as a public name.
            return host.isNotEmpty() && host.all { it.isDigit() }
        }
        val a = octets[0]!!
        val b = octets[1]!!
        return a == 0 || a == 10 || a == 127 ||
            (a == 100 && b in 64..127) ||
            (a == 169 && b == 254) ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168)
    }
}

/**
 * Relays must use encrypted wss://. Plain ws:// exposes traffic on the network, so it's only
 * accepted for a relay running on this device, which is useful for development.
 * Mirrors iOS `RelayURLValidator`.
 */
object RelayURLValidator {
    fun isAllowed(raw: String): Boolean {
        val uri = runCatching { URI(raw.trim()) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        val host = uri.host?.lowercase()?.trim('[', ']')?.takeIf { it.isNotEmpty() } ?: return false
        if (scheme == "wss") return true
        return scheme == "ws" && (host == "localhost" || host == "127.0.0.1" || host == "::1")
    }
}
