package com.smsoft.carnavigationhelper.diag

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.HandlerThread
import com.un4seen.bass.BassOutput
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors

/**
 * The audio diagnostics log of the process: a ring log in `files/diag/` (two parts, about 256 KB in all), written on
 * its own thread, read by Settings > Voice and audio > Audio diagnostics. The user cannot attach adb, so this file is
 * what shows why a prompt was cut. One line per prompt ([AnnounceDiag.line]) plus a few events. It holds timings and
 * device info only, never the spoken text ([PromptKind], [DiagFormat]).
 *
 * Nothing touches the disk on the constructing (main) thread: the files and the poll thread are opened lazily, the first
 * time on the writer thread or on the IO thread of a reader.
 */
class AnnounceDiagLog private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val dir = File(appContext.filesDir, "diag")
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "AnnounceDiagWriter").also { it.isDaemon = true } }
    private val thread by lazy { HandlerThread("AnnounceDiagPoll").also { it.start() } }

    // Opened on first use; older files with spoken text are removed first (see DiagFormat)
    private val io: FileRingIo by lazy {
        DiagFormat.migrate(dir, "announce.log", listOfNotNull(shareCopyFile(), savedCopyFile()))
        FileRingIo(dir)
    }
    private val ring: RingLog by lazy { RingLog(io) }

    /** For polling stream positions every few ms off the main thread. */
    val pollHandler: Handler by lazy { Handler(thread.looper) }

    @Volatile
    private var sessionLogged = false

    // Salt of the prompt hashes of this process: the same text has the same hash now, but nobody can look the words up
    private val salt = UUID.randomUUID().toString()

    /** The copy handed to the share sheet (cache, exposed by the FileProvider). Only a File object: no I/O. */
    fun shareCopyFile(): File = File(File(appContext.cacheDir, "diag-share"), "announce-diag.txt")

    /** The copy "Save copy" writes to the app's folder of the shared storage. Only a File object: no I/O. */
    fun savedCopyFile(): File? = appContext.getExternalFilesDir(null)?.let { File(it, "announce-diag.txt") }

    fun timeText(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT).format(Date())

    /** Output devices of the box now, e.g. "BLUETOOTH_A2DP,BUILTIN_SPEAKER". */
    fun devicesText(): String = try {
        AnnounceDiag.devicesText(audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map(AudioDeviceInfo::getType))
    } catch (_: Exception) {
        ""
    }

    /** Hash and kind of a prompt text for [PromptDiag]: the words themselves are never logged. */
    fun describe(text: String): Triple<String, Int, String> = Triple(PromptKind.of(text), text.length, PromptKind.hash(text, salt))

    fun write(line: String) {
        try {
            writer.execute { runCatching { ring.write(line) } }
        } catch (_: Exception) {
        }
    }

    fun event(text: String) {
        logSessionOnce()
        write(AnnounceDiag.event(timeText(), text))
    }

    /** "That one was quiet": the owner marks it while driving (button of the navigation menu); the line sits next to the prompt lines. */
    fun markQuiet() {
        val vol = try {
            "${audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)}/${audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}"
        } catch (_: Exception) {
            "-"
        }
        event("MARK quiet: the last prompt was too quiet (boxVol=$vol)")
    }

    fun prompt(d: PromptDiag) {
        logSessionOnce()
        write(AnnounceDiag.line(d))
    }

    /** Last [n] lines, oldest first. Reads the file: call off the main thread. */
    fun tail(n: Int): List<String> = runCatching { ring.tail(n) }.getOrDefault(emptyList())

    /** The whole log as text (both parts), for the export. Call off the main thread. */
    fun allText(): String = runCatching { ring.tail(Int.MAX_VALUE).joinToString(NL) }.getOrDefault("")

    /** Deletes the log and the exported copies (share copy, saved copy). Deletes files: call off the main thread. */
    fun clear() {
        runCatching { ring.clear() }
        runCatching { shareCopyFile().delete() }
        runCatching { savedCopyFile()?.delete() }
        sessionLogged = false
    }

    // Once per process: what the box is, as far as an app can see
    private fun logSessionOnce() {
        if (sessionLogged) return
        sessionLogged = true
        val stamp = timeText()
        // The wall clock of the box can be wrong at start: the monotonic stamp orders lines across sessions
        val elapsed = android.os.SystemClock.elapsedRealtime()
        val app = appVersion()
        try {
            // getprop is a process start: off the caller's thread
            writer.execute {
                val standby = readProp("ro.audio.flinger_standbytime_ms")
                runCatching {
                    ring.write(
                        AnnounceDiag.event(
                            stamp,
                            "session model=${android.os.Build.MODEL} sdk=${android.os.Build.VERSION.SDK_INT} dev=${devicesText().ifEmpty { "-" }} " +
                                "flingerStandby=${standby ?: "?"}ms nonStop=${BassOutput.nonStopApplied ?: "-"} format=${DiagFormat.VERSION} app=$app elapsed=${elapsed}ms",
                        ),
                    )
                }
            }
        } catch (_: Exception) {
        }
    }

    // BuildConfig is off: the version comes from the package manager
    private fun appVersion(): String = try {
        appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName.orEmpty().ifEmpty { "?" }
    } catch (_: Exception) {
        "?"
    }

    private fun readProp(name: String): String? = try {
        val p = Runtime.getRuntime().exec(arrayOf("getprop", name))
        val text = p.inputStream.bufferedReader().use { it.readText() }.trim()
        text.ifEmpty { null }
    } catch (_: Exception) {
        null
    }

    companion object {
        private const val NL = "\n"

        @Volatile
        private var instance: AnnounceDiagLog? = null

        fun get(context: Context): AnnounceDiagLog =
            instance ?: synchronized(this) { instance ?: AnnounceDiagLog(context).also { instance = it } }
    }
}
