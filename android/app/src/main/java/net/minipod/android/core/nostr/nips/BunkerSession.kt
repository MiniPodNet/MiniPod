package net.minipod.android.core.nostr.nips

import net.minipod.android.core.auth.KeyError

/**
 * NIP-46 Nostr Connect — `bunker://` URI parsing.
 *
 * Ported from iOS `BunkerSession.swift`. Format:
 *   bunker://<64-hex-pubkey>?relay=wss://...&secret=<64-hex>
 */
object BunkerSession {

    data class ParsedUri(
        val remotePubkey: String,
        val relays: List<String>,
        val secret: String?
    )

    fun parseUri(uri: String): ParsedUri {
        if (!uri.startsWith("bunker://")) throw KeyError.InvalidBunkerURI

        val withoutScheme = uri.removePrefix("bunker://")
        // Split on the first '?' only so relay URLs containing '?' survive.
        val qIndex = withoutScheme.indexOf('?')
        val pubkey = if (qIndex >= 0) withoutScheme.substring(0, qIndex) else withoutScheme

        if (pubkey.length != 64 || !pubkey.all { it.isHexDigit() }) {
            throw KeyError.InvalidBunkerURI
        }

        val relays = mutableListOf<String>()
        var secret: String? = null

        if (qIndex >= 0) {
            val query = withoutScheme.substring(qIndex + 1)
            for (param in query.split("&")) {
                val kv = param.split("=")
                if (kv.size < 2) continue
                val key = kv[0]
                val value = kv.drop(1).joinToString("=")
                when (key) {
                    "relay" -> {
                        val decoded = runCatching {
                            java.net.URLDecoder.decode(value, "UTF-8")
                        }.getOrNull() ?: continue
                        if (net.minipod.android.core.nostr.RelayURLValidator.isAllowed(decoded)) relays.add(decoded)
                    }
                    "secret" -> {
                        // NIP-46 secrets are arbitrary tokens (not necessarily 64-hex), so
                        // accept any non-empty percent-decoded value — reject only an empty one.
                        val decoded = runCatching {
                            java.net.URLDecoder.decode(value, "UTF-8")
                        }.getOrDefault(value)
                        if (decoded.isEmpty()) throw KeyError.InvalidBunkerURI
                        secret = decoded
                    }
                }
            }
        }

        if (relays.isEmpty()) throw KeyError.InvalidBunkerURI
        return ParsedUri(remotePubkey = pubkey, relays = relays, secret = secret)
    }

    private fun Char.isHexDigit(): Boolean =
        this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
}
