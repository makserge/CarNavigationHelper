package com.smsoft.carnavigationhelper.data

import java.io.ByteArrayOutputStream
import java.io.InputStream

/** Reads a response body without ever holding more than [maxBytes] (a server that sends more must not fill the memory). */
object BoundedRead {
    /** Largest response body any client of the app reads. */
    const val MAX_RESPONSE_BYTES = 5_000_000

    /** The bytes of [input] (not closed here), or null when it holds more than [maxBytes]. */
    fun bytesOrNull(input: InputStream, maxBytes: Int = MAX_RESPONSE_BYTES): ByteArray? {
        val limit = maxBytes.coerceAtMost(MAX_RESPONSE_BYTES)
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            if (out.size() + n > limit) return null
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    /** Same as [bytesOrNull], as UTF-8 text. */
    fun textOrNull(input: InputStream, maxBytes: Int = MAX_RESPONSE_BYTES): String? =
        bytesOrNull(input, maxBytes)?.toString(Charsets.UTF_8)
}
