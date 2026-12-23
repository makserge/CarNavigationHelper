package com.smsoft.carnavigationhelper.repository

// Rules for the add-on sync token and the second sync server key. Both travel in an HTTP header
// ("Authorization: Bearer <value>"), where only ASCII works across all clients: OkHttp and HttpURLConnection
// reject other characters, and Node sends them as Latin-1. The Media Sync API allows U+0021-U+007E only
// (Media Watcher refuses any other token), so spaces are not allowed either. Values are trimmed before the check
object AccessKeyRules {
    const val MIN_SERVER_KEY_LENGTH = 16

    fun isPrintableAscii(value: String): Boolean = value.all { it in '!'..'~' }

    // Empty means "not configured" and is allowed; the add-on decides the minimum length of its token
    fun isValidSyncToken(token: String): Boolean = isPrintableAscii(token.trim())

    fun isValidServerKey(key: String): Boolean {
        val trimmed = key.trim()
        return trimmed.length >= MIN_SERVER_KEY_LENGTH && isPrintableAscii(trimmed)
    }
}

// The add-on address typed in "Home Assistant sync": the one every sync (music, trips, EV settings) uses
object SyncAddressRules {
    // "" for an empty text (not configured); the address with a lower-case scheme and without trailing slashes;
    // a host[:port] typed without a scheme gets "http://" (the add-on is on the local network); null when the text
    // is no address (blank inside, no host, other scheme)
    fun normalize(input: String): String? {
        val text = input.trim()
        if (text.isEmpty()) return ""
        if (text.any { it.isWhitespace() }) return null
        val schemeEnd = text.indexOf("://")
        val full = if (schemeEnd < 0) {
            // "host:8100" or "192.168.8.233": a ':' before a '/' is a port, anything else with a scheme-like start is refused
            "http://$text"
        } else {
            val scheme = text.substring(0, schemeEnd).lowercase()
            if (scheme != "http" && scheme != "https") return null
            scheme + text.substring(schemeEnd)
        }
        val uri = try {
            java.net.URI(full)
        } catch (_: java.net.URISyntaxException) {
            return null
        }
        if (uri.host.isNullOrEmpty()) return null
        return full.trimEnd('/')
    }
}
