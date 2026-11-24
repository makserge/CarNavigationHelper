package com.smsoft.carnavigationhelper.trips

import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Crash-safe file writes: the content is written to a temp file, synced to disk, then renamed over the target. */
object AtomicFiles {
    private const val MOVE_ATTEMPTS = 3
    private const val MOVE_RETRY_MS = 20L

    /** True when [text] is in [file] completely. On false the old content of [file] is untouched. */
    fun write(file: File, text: String): Boolean {
        val tmp = File(file.parentFile, file.name + ".tmp")
        return try {
            FileOutputStream(tmp).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            // A rename over the target can fail for a moment when something else has the target open (on Windows a virus
            // scanner or an indexer right after a write; this showed as a trip that was silently missing in a unit test
            // that adds 250 trips in a row): try a few times before the write counts as failed
            var attempt = 0
            while (true) {
                try {
                    try {
                        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    } catch (_: AtomicMoveNotSupportedException) {
                        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    }
                    break
                } catch (e: java.io.IOException) {
                    if (++attempt >= MOVE_ATTEMPTS) throw e
                    Thread.sleep(MOVE_RETRY_MS)
                }
            }
            true
        } catch (_: Exception) {
            runCatching { tmp.delete() }
            false
        }
    }
}
