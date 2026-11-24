package com.smsoft.carnavigationhelper.data.transfer

import java.io.File
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

// Timing lines of the transfers (per file, chosen stream count, probe results), written to logcat and to a small ring
// log in the app's files folder that a later screen can show. Never throws: a log must not break a transfer.
// Pure JVM: logcat is reached through [logcat], which writes to android.util.Log on the device and is a no-op in unit
// tests.
object TransferLog {
    const val FILE_NAME = "transfer.log"
    const val MAX_FILE_BYTES = 256L * 1024

    private val lock = Any()

    @Volatile
    private var file: File? = null

    @Volatile
    var logcat: (tag: String, message: String) -> Unit = { tag, message -> androidLog(tag, message) }

    private val stamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")

    // Where the ring log lives. Safe to call again; the first folder wins until [reset]
    fun install(dir: File) {
        if (file != null) return
        runCatching { dir.mkdirs() }
        file = File(dir, FILE_NAME)
    }

    fun reset() {
        file = null
    }

    fun log(tag: String, message: String) {
        runCatching { logcat("Transfer.$tag", message) }
        val target = file ?: return
        try {
            synchronized(lock) {
                if (target.length() > MAX_FILE_BYTES) {
                    val old = File(target.path + ".1")
                    old.delete()
                    target.renameTo(old)
                }
                target.appendText("${LocalDateTime.now().format(stamp)} [$tag] $message\n", Charsets.UTF_8)
            }
        } catch (_: IOException) {
        } catch (_: RuntimeException) {
        }
    }

    // The newest lines (older ring file first), for a debug screen
    fun tail(maxLines: Int = 200): List<String> {
        val target = file ?: return emptyList()
        return try {
            synchronized(lock) {
                val lines = ArrayList<String>()
                File(target.path + ".1").takeIf { it.isFile }?.let { lines += it.readLines() }
                if (target.isFile) lines += target.readLines()
                lines.takeLast(maxLines)
            }
        } catch (_: IOException) {
            emptyList()
        }
    }

    private fun androidLog(tag: String, message: String) {
        try {
            android.util.Log.i(tag, message)
        } catch (_: Throwable) {
            // Unit tests: the Android stubs throw
        }
    }
}
