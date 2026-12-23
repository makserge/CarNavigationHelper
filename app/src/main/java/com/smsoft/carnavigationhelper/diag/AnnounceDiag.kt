package com.smsoft.carnavigationhelper.diag

import android.media.AudioDeviceInfo
import java.io.File
import java.util.Locale

/** What is known about one prompt, for one line of the audio diagnostics log. Everything unknown is null. */
data class PromptDiag(
    /** Wall clock text of the prompt (the caller formats it), e.g. "2026-11-23 14:03:11.250". */
    val timeText: String,
    val route: String,
    val priority: String,
    /** ms from speak() to the end of the render (cache read or synthesis). */
    val renderMs: Long? = null,
    /** ms from speak() until the prompt was handed to its output (the navigation stream). */
    val dueToStartMs: Long? = null,
    val leadInMs: Int = 0,
    val padMs: Int = 0,
    /** ms the prompt waited for the readiness signal of the path, and how it ended ("ready", "timeout", "skip"). */
    val readyWaitMs: Long? = null,
    val readyResult: String? = null,
    /** Why the prompt did not start the normal way, e.g. "nav-init-failed" (the navigation stream is tried a second time). */
    val fallbackReason: String? = null,
    val focus: String = "no",
    val ownMusic: Boolean = false,
    val musicActive: Boolean? = null,
    val keeperRunning: Boolean = false,
    val keeperRunningMs: Long? = null,
    /** BASS_IsStarted() just before BASS_ChannelPlay: 0 = the output device was stopped (a cold start). */
    val bassStartedBefore: Int? = null,
    /** ms since the end of the last prompt that ended by itself in this process (the keep-alive is not counted), null = none yet. */
    val sinceLastPromptMs: Long? = null,
    /** ms the speech engine had not rendered anything when the prompt was handed over (null = never in this process). */
    val engineIdleMs: Long? = null,
    /** ms from BASS_ChannelPlay until the position of the prompt stream first moved / passed the lead-in. */
    val posAdvanceMs: Long? = null,
    val posLeadMs: Long? = null,
    /** Output devices of the box, e.g. "BLUETOOTH_A2DP,BUILTIN_SPEAKER". */
    val devices: String = "",
    /** System voice: ms from the primer start to the engine's onStart callback. */
    val primerToEngineMs: Long? = null,
    /**
     * What the prompt was, without its words (street names, destinations and charger names are a location trail):
     * [PromptKind] (far/near/now/other), the length of the text and a short salted hash (same text, same hash within one
     * process, so repeats can be seen).
     */
    val kind: String = PromptKind.OTHER,
    val textLength: Int = 0,
    val textHash: String = "",
    /** Playback configurations of the device when the burst opened ("media=2 speech=0 ..."), null = not read. */
    val players: String? = null,
    /** The other-music decision and its inputs, e.g. "other=false media=2 base=1/false". */
    val otherMusic: String? = null,
    /** The voice the prompt was rendered with ("language-default" when the engine has no voice list), null = not known. */
    val voice: String? = null,
    /** Sample rate of the rendered prompt in Hz. */
    val sampleRate: Int? = null,
    /** The +6 dB LoudnessEnhancer of the navigation stream track: "on(+600mB)", "off", "failed", "pending", "unknown". */
    val enhancer: String? = null,
    /** Box media volume index and maximum when the prompt started, e.g. "9/30". */
    val boxVolume: String? = null,
    /** The focus setting of the burst ("always", "plan", "never"). */
    val focusMode: String? = null,
    /** Active RMS and peak (dBFS) of the samples handed to the track, and the settings that made them. */
    val outRmsDb: Double? = null,
    val outPeakDb: Double? = null,
    val gainDb: Double? = null,
    val volumePercent: Int? = null,
    /** The output device the track was routed to after play(), e.g. "BUS" ("-" when not known). */
    val routed: String? = null,
    /** The music level of the own player: "0.80->0.16" (full -> ducked) while it plays, else null. */
    val ownDuck: String? = null,
    /** Cold stream (effective: after the "no cold start next to music" test), the raw decision, and the idle flag. */
    val cold: Boolean? = null,
    val coldRaw: Boolean? = null,
    val idle: Boolean? = null,
    /** ms from play() to the first moved playback head of the prompt track (a cold output or channel: longer). */
    val startLagMs: Long? = null,
    /** BASS_ATTRIB_VOL of the own music when the line was written (about the first word) and the ducked/full levels. */
    val musicVol: String? = null,
    /** The loudness effect read again about 300 ms after play(): "enabled=true,control=true" / "samples" / "none". */
    val enhancerLater: String? = null,
    /** AudioTrack underruns of the prompt so far. */
    val underruns: Int? = null,
    /** The guidance keep-alive: "off", "alive", "restarting", "dead(...)". */
    val keepAliveGuidance: String? = null,
    /** The test switches: "coldNextToMusic=on enh=effect kaLevel=-72". */
    val tests: String? = null,
    /** 17a: ms the main thread spent starting the output (samples, AudioTrack, loudness effect); null = not measured. */
    val startCallMs: Long? = null,
    /** 17a: ms the delayed start of a cold stream came later than asked: the main thread was busy. */
    val startLateMs: Long? = null,
    /** 17a: the prompt started right after another one was cut for it. */
    val afterCut: Boolean? = null,
)

/** The kind of a prompt from its text (pure, unit-tested): "In 800 meters" is far, "In 100 meters" near, "Now" now. */
object PromptKind {
    const val FAR = "far"
    const val NEAR = "near"
    const val NOW = "now"
    const val OTHER = "other"

    /** Distances from this one on count as far (in meters). */
    const val FAR_FROM_M = 400.0

    private val distance = Regex("^in\\s+(\\d+(?:[.,]\\d+)?)\\s*(kilometers?|kilometern|km|meters?|metern|m)\\b", RegexOption.IGNORE_CASE)
    private val nowWord = Regex("^(now|jetzt)\\b", RegexOption.IGNORE_CASE)

    fun of(text: String): String {
        val t = text.trim()
        if (nowWord.containsMatchIn(t)) return NOW
        val m = distance.find(t) ?: return OTHER
        val value = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return OTHER
        val meters = if (m.groupValues[2].lowercase(Locale.ROOT).startsWith("k")) value * 1000.0 else value
        return if (meters >= FAR_FROM_M) FAR else NEAR
    }

    /** A short hash (8 hex digits) of [text] with [salt]: no way back to the words, but equal texts look equal. */
    fun hash(text: String, salt: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-1").digest((salt + "\u0000" + text.trim()).toByteArray(Charsets.UTF_8))
        return digest.take(4).joinToString("") { "%02x".format(it) }
    }
}

/** The text lines of the audio diagnostics log (pure, unit-tested). */
object AnnounceDiag {
    private fun v(x: Any?): String = x?.toString() ?: "-"

    fun line(d: PromptDiag): String {
        val focus = d.focus
        val keeper = if (d.keeperRunning) "on(${v(d.keeperRunningMs)}ms)" else "off"
        val reason = if (d.fallbackReason != null) " reason=${d.fallbackReason}" else ""
        return buildString {
            append(d.timeText).append(" prompt route=").append(d.route).append(reason)
            append(" prio=").append(d.priority)
            append(" render=").append(v(d.renderMs)).append("ms")
            append(" due2start=").append(v(d.dueToStartMs)).append("ms")
            append(" lead=").append(d.leadInMs).append("ms pad=").append(d.padMs).append("ms")
            append(" readyWait=").append(v(d.readyWaitMs)).append("ms/").append(v(d.readyResult))
            append(" focus=").append(focus)
            append(" ownMusic=").append(d.ownMusic)
            append(" musicActive=").append(v(d.musicActive))
            append(" keeper=").append(keeper)
            append(" bassStarted=").append(v(d.bassStartedBefore))
            append(" sincePrompt=").append(v(d.sinceLastPromptMs)).append("ms")
            append(" engineIdle=").append(v(d.engineIdleMs)).append("ms")
            append(" posAdvance=").append(v(d.posAdvanceMs)).append("ms")
            append(" posLead=").append(v(d.posLeadMs)).append("ms")
            append(" primer2engine=").append(v(d.primerToEngineMs)).append("ms")
            append(" dev=").append(d.devices.ifEmpty { "-" })
            append(" players=").append(d.players?.replace(' ', ',') ?: "-")
            append(" other=").append(d.otherMusic?.replace(' ', ',') ?: "-")
            append(" kind=").append(d.kind).append(" len=").append(d.textLength).append(" hash=").append(d.textHash.ifEmpty { "-" })
            append(" voice=").append(d.voice?.replace(' ', '_') ?: "-")
            append(" rate=").append(v(d.sampleRate)).append("Hz")
            append(" enh=").append(v(d.enhancer))
            append(" boxVol=").append(v(d.boxVolume))
            append(" focusMode=").append(v(d.focusMode))
            append(" outRms=").append(d.outRmsDb?.let { String.format(Locale.ROOT, "%.1fdB", it) } ?: "-")
            append(" peak=").append(d.outPeakDb?.let { String.format(Locale.ROOT, "%.1fdB", it) } ?: "-")
            append(" gain=").append(d.gainDb?.let { String.format(Locale.ROOT, "%.1fdB", it) } ?: "-")
            append(" vol=").append(d.volumePercent?.let { "$it%" } ?: "-")
            append(" routed=").append(d.routed ?: "-")
            append(" duck=").append(d.ownDuck ?: "-")
            append(" cold=").append(d.cold?.let { if (it) "yes" else "no" } ?: "-")
            append("(raw=").append(d.coldRaw?.let { if (it) "yes" else "no" } ?: "-").append(")")
            append(" idle=").append(d.idle?.let { if (it) "yes" else "no" } ?: "-")
            append(" startLag=").append(v(d.startLagMs)).append("ms")
            append(" musicVol=").append(d.musicVol ?: "-")
            append(" enh2=").append(d.enhancerLater ?: "-")
            append(" underruns=").append(v(d.underruns))
            append(" ka=").append(d.keepAliveGuidance ?: "-")
            append(" tests=").append(d.tests?.replace(' ', ',') ?: "-")
            // 17a (only when measured, older lines stay as they were)
            if (d.startCallMs != null) append(" startCall=").append(d.startCallMs).append("ms")
            if (d.startLateMs != null) append(" startLate=").append(d.startLateMs).append("ms")
            if (d.afterCut != null) append(" afterCut=").append(if (d.afterCut) "yes" else "no")
        }
    }

    /** The line of a throwaway warm render of the speech engine (never played): "warm render 420ms gap=61000ms". */
    fun warmLine(renderMs: Long, gapMs: Long?): String = "warm render ${renderMs}ms gap=${v(gapMs)}ms"

    /** A free-form event line (burst end, fallback, keeper start/stop, session info). */
    fun event(timeText: String, text: String): String = "$timeText ${text.replace('\n', ' ')}"

    /** Short names of the output device types (AudioDeviceInfo.TYPE_*). */
    fun deviceTypeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "BUILTIN_SPEAKER"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "BUILTIN_EARPIECE"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "WIRED_HEADSET"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "WIRED_HEADPHONES"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "BLUETOOTH_SCO"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "BLUETOOTH_A2DP"
        AudioDeviceInfo.TYPE_HDMI -> "HDMI"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB_DEVICE"
        AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB_ACCESSORY"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB_HEADSET"
        AudioDeviceInfo.TYPE_AUX_LINE -> "AUX_LINE"
        AudioDeviceInfo.TYPE_TELEPHONY -> "TELEPHONY"
        AudioDeviceInfo.TYPE_BUS -> "BUS"
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "REMOTE_SUBMIX"
        else -> "TYPE_$type"
    }

    fun devicesText(types: List<Int>): String = types.map(::deviceTypeName).distinct().joinToString(",")

    /** Duration helper: ms between two elapsed-realtime marks, null when one is unknown. */
    fun delta(fromMs: Long?, toMs: Long?): Long? = if (fromMs == null || toMs == null) null else toMs - fromMs

    fun formatSeconds(ms: Long): String = String.format(Locale.ROOT, "%.1f s", ms / 1000.0)
}

/** The storage behind a [RingLog]: one current part and one old part. */
interface RingIo {
    fun length(): Long
    fun append(text: String)

    /** The current part becomes the old one (the previous old one is dropped); the current one is empty. */
    fun rotate()
    fun readAll(): String
    fun clear()
}

/**
 * A log of two parts: when the current part would grow beyond [maxBytesPerFile], it becomes the old part and a new one
 * starts, so the total stays within twice that (pure with an injected [RingIo], unit-tested). Thread safe.
 */
class RingLog(private val io: RingIo, private val maxBytesPerFile: Long = DEFAULT_PART_BYTES) {
    @Synchronized
    fun write(line: String) {
        val text = line.trimEnd('\n') + "\n"
        val size = text.toByteArray(Charsets.UTF_8).size
        if (io.length() > 0 && io.length() + size > maxBytesPerFile) io.rotate()
        io.append(text)
    }

    /** The last [n] lines, oldest first. */
    @Synchronized
    fun tail(n: Int): List<String> = io.readAll().lines().filter { it.isNotEmpty() }.takeLast(n.coerceAtLeast(0))

    @Synchronized
    fun clear() = io.clear()

    companion object {
        /** Two parts of 128 KB: about 256 KB in all. */
        const val DEFAULT_PART_BYTES = 128L * 1024
    }
}

/** [RingIo] on two files of a directory (java.io only). */
class FileRingIo(private val dir: File, name: String = "announce.log") : RingIo {
    val current = File(dir, name)
    val old = File(dir, "$name.1")

    init {
        dir.mkdirs()
    }

    override fun length(): Long = if (current.exists()) current.length() else 0L

    override fun append(text: String) {
        dir.mkdirs()
        current.appendText(text, Charsets.UTF_8)
    }

    override fun rotate() {
        if (old.exists()) old.delete()
        if (current.exists()) current.renameTo(old)
    }

    override fun readAll(): String =
        (if (old.exists()) old.readText(Charsets.UTF_8) else "") + (if (current.exists()) current.readText(Charsets.UTF_8) else "")

    override fun clear() {
        old.delete()
        current.delete()
    }
}

/**
 * The format version of the log files (pure java.io, unit-tested). Version 1 lines carried the first 60 characters of the
 * spoken prompt (street names, destinations); from [VERSION] 2 on no text is logged. The first start with the new
 * version removes every older copy: both ring parts and the exported copies ([oldCopies]), so neither the screen nor
 * Share / Save copy can hand out an older file with text.
 */
object DiagFormat {
    const val VERSION = 2
    private const val MARKER = "format"

    /** True when old files were removed (the marker did not say [VERSION]). */
    fun migrate(dir: File, ringName: String, oldCopies: List<File>): Boolean {
        dir.mkdirs()
        val marker = File(dir, MARKER)
        val have = try {
            if (marker.exists()) marker.readText(Charsets.UTF_8).trim() else null
        } catch (_: Exception) {
            null
        }
        if (have == VERSION.toString()) return false
        File(dir, ringName).delete()
        File(dir, "$ringName.1").delete()
        oldCopies.forEach { runCatching { it.delete() } }
        runCatching { marker.writeText(VERSION.toString(), Charsets.UTF_8) }
        return true
    }
}
