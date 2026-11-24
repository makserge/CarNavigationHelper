package com.smsoft.carnavigationhelper.ui.sync

import android.content.res.Resources
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.data.transfer.TransferPhase
import com.smsoft.carnavigationhelper.data.transfer.TransferProgress
import java.util.Locale

/**
 * The words of the sync progress, made from [SyncProgressRules] and the string resources. One place for the block in
 * the settings, the card on the map and the notification, so all three say the same.
 */
/**
 * Debug builds only: a failure text the debug feeder (src/debug, SyncProgressDebugReceiver) shows with its made-up
 * "failed" state. Nothing in a release build ever sets it, so it stays null there.
 */
object SyncProgressPreviewState {
    val reason = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
}

class SyncProgressText(private val res: Resources) {
    private val locale: Locale get() = res.configuration.locales[0] ?: Locale.getDefault()

    fun phase(p: TransferProgress, kind: SyncKind): String = res.getString(SyncProgressRules.phaseText(p, kind))

    fun percent(percent: Int): String = res.getString(R.string.sync_progress_percent, percent)

    /** "1.44 GB of 3.42 GB"; with an unknown total only what is here ("120.3 MB copied"); null when nothing is known. */
    fun amount(p: TransferProgress): String? {
        val known = SyncProgressRules.fraction(p) != null
        return when {
            known -> res.getString(
                R.string.sync_progress_amount,
                SyncProgressRules.formatBytes(p.bytesDone.coerceIn(0, p.bytesTotal), locale, unitOf = p.bytesTotal),
                SyncProgressRules.formatBytes(p.bytesTotal, locale),
            )
            p.bytesDone > 0 -> res.getString(R.string.sync_progress_amount_only, SyncProgressRules.formatBytes(p.bytesDone, locale))
            else -> null
        }
    }

    /** "1.9 GB left"; null when the total is unknown or nothing is left. */
    fun left(p: TransferProgress): String? {
        val left = SyncProgressRules.bytesLeft(p) ?: return null
        if (left <= 0) return null
        return res.getString(R.string.sync_progress_left, SyncProgressRules.formatLeft(left, locale))
    }

    fun speed(bytesPerSecond: Double): String = SyncProgressRules.formatSpeed(bytesPerSecond, locale)

    fun eta(phrase: EtaPhrase): String = when (phrase) {
        EtaPhrase.Calculating -> res.getString(R.string.sync_progress_eta_calculating)
        EtaPhrase.UnderMinute -> res.getString(R.string.sync_progress_eta_under_minute)
        is EtaPhrase.Minutes -> res.getString(R.string.sync_progress_eta_minutes, phrase.minutes)
        is EtaPhrase.Hours ->
            if (phrase.minutes == 0) res.getString(R.string.sync_progress_eta_hours, phrase.hours)
            else res.getString(R.string.sync_progress_eta_hours_minutes, phrase.hours, phrase.minutes)
    }

    /** The time left with whole words, for a screen reader. */
    fun etaSpoken(phrase: EtaPhrase): String = when (phrase) {
        EtaPhrase.Calculating -> res.getString(R.string.sync_progress_eta_calculating_cd)
        EtaPhrase.UnderMinute -> res.getString(R.string.sync_progress_eta_under_minute)
        is EtaPhrase.Minutes -> res.getQuantityString(R.plurals.sync_progress_eta_minutes_cd, phrase.minutes, phrase.minutes)
        is EtaPhrase.Hours ->
            if (phrase.minutes == 0) {
                res.getQuantityString(R.plurals.sync_progress_eta_hours_cd, phrase.hours, phrase.hours)
            } else {
                res.getString(
                    R.string.sync_progress_eta_hours_minutes_cd,
                    res.getQuantityString(R.plurals.sync_progress_hours_cd, phrase.hours, phrase.hours),
                    res.getQuantityString(R.plurals.sync_progress_minutes_cd, phrase.minutes, phrase.minutes),
                )
            }
    }

    /** "120 of 300 files"; after the end "300 files"; null when no files were planned. */
    fun files(p: TransferProgress): String? {
        val done = SyncProgressRules.filesDone(p) ?: return null
        return if (p.phase == TransferPhase.DONE && done == p.filesTotal && !SyncProgressRules.incomplete(p)) {
            res.getQuantityString(R.plurals.sync_progress_files_total, p.filesTotal, p.filesTotal)
        } else {
            res.getQuantityString(R.plurals.sync_progress_files, p.filesTotal, done, p.filesTotal)
        }
    }

    /** "01 Song.mp3 and 3 more" */
    fun current(p: TransferProgress): String? {
        val c = SyncProgressRules.currentFiles(p.currentFiles) ?: return null
        return if (c.more > 0) res.getString(R.string.sync_progress_file_more, c.first, c.more) else c.first
    }

    /** "4 streams · link 38 MB/s · limited by the network" */
    fun link(info: LinkInfo): String = buildList {
        if (info.streams > 0) add(res.getQuantityString(R.plurals.sync_progress_streams, info.streams, info.streams))
        info.ceilingBytesPerSecond?.let { add(res.getString(R.string.sync_progress_link, speed(it))) }
        when (val use = info.use) {
            null -> {}
            LinkUse.AtLimit -> add(res.getString(R.string.sync_progress_link_limit))
            is LinkUse.Share -> add(res.getString(R.string.sync_progress_link_share, use.percent))
        }
    }.joinToString(SEPARATOR)

    /**
     * One line for the notification and the card: "42 % · 1.44 GB of 3.42 GB · 8.3 MB/s · about 4 min left" while
     * copying, the phase text in every other state. [speed] and [etaSeconds] are the values on the screen (smoothed).
     * [withAmount] = false leaves the sizes out (the short form).
     */
    fun line(p: TransferProgress, kind: SyncKind, speed: Double?, etaSeconds: Long?, withAmount: Boolean = true, withSpeed: Boolean = true): String {
        if (p.phase != TransferPhase.COPYING) return phase(p, kind)
        val percent = SyncProgressRules.percent(p)
        return buildList {
            if (percent != null) add(percent(percent))
            if (withAmount || percent == null) amount(p)?.let { add(it) }
            if (SyncProgressRules.isStalled(p)) {
                add(res.getString(R.string.sync_progress_stalled_short))
            } else {
                if (withSpeed && speed != null && speed >= SyncProgressRules.STALLED_BELOW_BPS) add(speed(speed))
                if (percent != null && etaSeconds != null) add(eta(SyncProgressRules.etaPhrase(etaSeconds)))
            }
            if (isEmpty()) add(phase(p, kind))
        }.joinToString(SEPARATOR)
    }

    /** The whole state in one sentence for a screen reader. */
    fun description(p: TransferProgress, kind: SyncKind, etaSeconds: Long?, reason: String?): String = buildList {
        add(phase(p, kind).trimEnd('…', '.'))
        val running = SyncProgressRules.isActive(p)
        SyncProgressRules.percent(p)?.takeIf { SyncProgressRules.barState(p) != SyncBarState.DONE }?.let {
            add(res.getString(R.string.sync_progress_percent_cd, it))
        }
        amount(p)?.let { add(it) }
        if (p.phase == TransferPhase.COPYING) {
            if (SyncProgressRules.isStalled(p)) add(res.getString(R.string.sync_progress_stalled_short))
            else if (SyncProgressRules.fraction(p) != null) add(etaSpoken(SyncProgressRules.etaPhrase(etaSeconds)))
        }
        if (running || p.phase == TransferPhase.DONE) files(p)?.let { add(it) }
        if (!running && !reason.isNullOrBlank()) add(reason)
    }.joinToString(", ")

    companion object {
        const val SEPARATOR = " · "
    }
}
