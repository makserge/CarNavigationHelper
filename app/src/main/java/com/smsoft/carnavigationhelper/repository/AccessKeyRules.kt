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
