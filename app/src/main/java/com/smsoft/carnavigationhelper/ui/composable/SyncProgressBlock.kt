package com.smsoft.carnavigationhelper.ui.composable

import android.os.SystemClock
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.data.transfer.TransferPhase
import com.smsoft.carnavigationhelper.data.transfer.TransferProgress
import com.smsoft.carnavigationhelper.ui.sync.DescriptionHold
import com.smsoft.carnavigationhelper.ui.sync.EtaReadout
import com.smsoft.carnavigationhelper.ui.sync.SpeedReadout
import com.smsoft.carnavigationhelper.ui.sync.SyncBarState
import com.smsoft.carnavigationhelper.ui.sync.SyncKind
import com.smsoft.carnavigationhelper.ui.sync.SyncProgressRules
import com.smsoft.carnavigationhelper.ui.sync.SyncProgressText
import com.smsoft.carnavigationhelper.ui.theme.LocalNight

/** REGULAR: the block of the settings (large type, every detail). COMPACT: one pill line with a thin bar (the map). */
enum class SyncProgressVariant { REGULAR, COMPACT }

@Immutable
data class SyncProgressColors(
    val container: Color,
    val text: Color,
    val subText: Color,
    val accent: Color,
    /** The part of the bar that is not filled. */
    val track: Color,
    /** A copy that stands still. */
    val warning: Color,
    val error: Color,
    val border: BorderStroke? = null,
)

/** Sizes of the compact variant in dp (the text sizes are final sizes, as in NavMetrics). */
@Immutable
data class SyncCompactSizes(
    val heightDp: Float = 48f,
    val textDp: Float = 20f,
    val iconDp: Float = 24f,
    val paddingDp: Float = 16f,
    val barDp: Float = 5f,
)

object SyncProgressDefaults {
    /** The colours of the theme around the block (the settings: [com.smsoft.carnavigationhelper.ui.screen.settings.SettingsTheme]). */
    @Composable
    fun colors(): SyncProgressColors {
        val scheme = MaterialTheme.colorScheme
        return SyncProgressColors(
            container = scheme.surfaceContainer,
            text = scheme.onSurface,
            subText = scheme.onSurfaceVariant,
            accent = scheme.primary,
            track = scheme.surfaceContainerHighest,
            warning = scheme.tertiary,
            error = scheme.error,
            border = BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = 0.5f)),
        )
    }

    /** The colours of the cards over the map (day / night). */
    @Composable
    internal fun mapColors(): SyncProgressColors {
        val screen = screenColors()
        val night = LocalNight.current
        return SyncProgressColors(
            container = screen.card,
            text = screen.text,
            subText = screen.subText,
            accent = screen.accent,
            track = screen.track,
            warning = if (night) Color(0xFFFFB300) else Color(0xFF9A6400),
            error = screen.error,
            border = screen.border,
        )
    }
}

/** What the block writes right now: the numbers are the smoothed ones, the description the held one. */
private class SyncReadout(val speed: Double?, val etaSeconds: Long?, val description: String)

/**
 * Smooths what changes many times a second: the speed ([SpeedReadout]), the time left ([EtaReadout]) and the text for
 * a screen reader ([DescriptionHold], about every 10 s).
 */
@Composable
private fun rememberSyncReadout(progress: TransferProgress, kind: SyncKind, reason: String?, text: SyncProgressText): SyncReadout {
    // A new run starts with fresh averages
    val speedReadout = remember(progress.startedAtMs) { SpeedReadout() }
    val etaReadout = remember(progress.startedAtMs) { EtaReadout() }
    val hold = remember(kind) { DescriptionHold() }
    return remember(progress, kind, reason, text) {
        val now = SystemClock.elapsedRealtime()
        val copying = progress.phase == TransferPhase.COPYING
        val speed = speedReadout.update(now, progress.bytesPerSecond.takeIf { copying })
        val eta = etaReadout.update(now, SyncProgressRules.etaSeconds(SyncProgressRules.bytesLeft(progress), speed).takeIf { copying })
        val description = hold.update(
            now,
            Triple(progress.phase, SyncProgressRules.barState(progress), reason),
            text.description(progress, kind, eta, reason),
        )
        SyncReadout(speed, eta, description)
    }
}

/**
 * The progress of a transfer (music sync, map download): what is happening, how far it is, how long it takes.
 *
 * REGULAR, from top to bottom: the phase ("Copying music"), the percentage and the time left in large type, the bar,
 * "1.44 GB of 3.42 GB · 1.9 GB left" with the speed, the files with the name of the current one, and small the streams
 * with the measured link. The bar moves without a number while the total is not known; it turns amber when no bytes
 * arrive and red after a failure ([reason] says why).
 *
 * [caption] is a small line above the phase ("Automatic sync"). [action] sits at the end of the first row (Stop).
 * A screen reader gets one summary of the whole block, renewed about every 10 s and at every change of the state.
 */
@Composable
fun SyncProgressBlock(
    progress: TransferProgress,
    kind: SyncKind,
    modifier: Modifier = Modifier,
    variant: SyncProgressVariant = SyncProgressVariant.REGULAR,
    caption: String? = null,
    reason: String? = null,
    colors: SyncProgressColors = SyncProgressDefaults.colors(),
    compactSizes: SyncCompactSizes = SyncCompactSizes(),
    /** COMPACT: a tap on the pill (null = not tappable). */
    onClick: (() -> Unit)? = null,
    action: (@Composable () -> Unit)? = null,
) {
    // Read through the configuration, so a change of the language builds the texts again
    val configuration = LocalConfiguration.current
    val resources = LocalContext.current.resources
    val text = remember(configuration, resources) { SyncProgressText(resources) }
    val readout = rememberSyncReadout(progress, kind, reason, text)
    when (variant) {
        SyncProgressVariant.REGULAR -> RegularBlock(progress, kind, modifier, caption, reason, colors, text, readout, action)
        SyncProgressVariant.COMPACT -> CompactPill(progress, kind, modifier, colors, compactSizes, text, readout, onClick)
    }
}

private fun barColor(state: SyncBarState, colors: SyncProgressColors): Color = when (state) {
    SyncBarState.STALLED -> colors.warning
    SyncBarState.FAILED -> colors.error
    SyncBarState.STOPPED -> colors.subText
    else -> colors.accent
}

/** Digits of the same width, so a changing number does not move the text beside it. */
private val Tabular = TextStyle(fontFeatureSettings = "tnum")

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RegularBlock(
    p: TransferProgress,
    kind: SyncKind,
    modifier: Modifier,
    caption: String?,
    reason: String?,
    colors: SyncProgressColors,
    text: SyncProgressText,
    readout: SyncReadout,
    action: (@Composable () -> Unit)?,
) {
    val state = SyncProgressRules.barState(p)
    val percent = SyncProgressRules.percent(p)
    val copying = p.phase == TransferPhase.COPYING
    val stalled = state == SyncBarState.STALLED
    val typography = MaterialTheme.typography
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = colors.container,
        contentColor = colors.text,
        border = colors.border,
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // The one node a screen reader meets: the held summary of everything below
                Column(
                    Modifier
                        .weight(1f)
                        .clearAndSetSemantics {
                            contentDescription = readout.description
                            heading()
                        },
                ) {
                    if (!caption.isNullOrBlank()) {
                        Text(caption, style = typography.labelMedium, color = colors.subText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Text(
                        text.phase(p, kind),
                        style = typography.titleMedium,
                        color = if (state == SyncBarState.FAILED) colors.error else colors.text,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (action != null) {
                    Box(Modifier.padding(start = 12.dp)) { action() }
                }
            }
            // Everything below is in the summary above
            Column(Modifier.clearAndSetSemantics { }) {
                val eta = when {
                    !copying || percent == null -> null
                    stalled -> null
                    else -> text.eta(SyncProgressRules.etaPhrase(readout.etaSeconds))
                }
                if (percent != null && state != SyncBarState.DONE) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        itemVerticalAlignment = Alignment.Bottom,
                    ) {
                        Text(
                            text.percent(percent),
                            style = typography.headlineSmall.merge(Tabular),
                            fontSize = 40.sp,
                            lineHeight = 44.sp,
                            fontWeight = FontWeight.Bold,
                            color = colors.text,
                            maxLines = 1,
                        )
                        if (eta != null) {
                            Text(
                                eta,
                                style = typography.titleMedium.merge(Tabular),
                                color = colors.text,
                                maxLines = 1,
                                modifier = Modifier.padding(bottom = 5.dp),
                            )
                        }
                    }
                }
                SyncBar(
                    fraction = SyncProgressRules.barFraction(p),
                    color = barColor(state, colors),
                    track = colors.track,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp).height(12.dp),
                )
                // Sizes at the left, the speed at the right
                val amount = when {
                    state == SyncBarState.DONE ->
                        listOfNotNull(text.files(p), text.amount(p.copy(bytesTotalKnown = false))?.takeIf { p.bytesDone > 0 })
                            .joinToString(SyncProgressText.SEPARATOR).ifEmpty { null }
                    else -> listOfNotNull(text.amount(p), text.left(p).takeIf { SyncProgressRules.isActive(p) })
                        .joinToString(SyncProgressText.SEPARATOR).ifEmpty { null }
                }
                val speed = readout.speed?.takeIf { copying && !stalled && it >= SyncProgressRules.STALLED_BELOW_BPS }?.let { text.speed(it) }
                if (amount != null || speed != null || stalled) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        if (amount != null) {
                            Text(amount, style = typography.bodyLarge.merge(Tabular), color = colors.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        if (stalled) {
                            Text(stringResource(R.string.sync_progress_stalled), style = typography.bodyLarge, color = colors.warning, maxLines = 1)
                        } else if (speed != null) {
                            Text(speed, style = typography.bodyLarge.merge(Tabular), fontWeight = FontWeight.SemiBold, color = colors.text, maxLines = 1)
                        }
                    }
                }
                if (!reason.isNullOrBlank() && !SyncProgressRules.isActive(p)) {
                    Text(
                        reason,
                        style = typography.bodyMedium,
                        color = if (state == SyncBarState.FAILED) colors.error else colors.subText,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                if (SyncProgressRules.isActive(p)) {
                    val files = listOfNotNull(text.files(p), text.current(p)).joinToString(SyncProgressText.SEPARATOR)
                    if (files.isNotEmpty()) {
                        Text(
                            files,
                            style = typography.bodyMedium.merge(Tabular),
                            color = colors.subText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                    val link = SyncProgressRules.linkInfo(p, readout.speed)?.let { text.link(it) }.orEmpty()
                    if (link.isNotEmpty()) {
                        Text(
                            link,
                            style = typography.bodySmall.merge(Tabular),
                            color = colors.subText.copy(alpha = 0.85f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                }
            }
        }
    }
}

/** The bar: filled to [fraction], or moving while it is null. Rounded ends, no gap, no stop mark. */
@Composable
private fun SyncBar(fraction: Float?, color: Color, track: Color, modifier: Modifier = Modifier, round: Boolean = true) {
    val shape = if (round) RoundedCornerShape(percent = 50) else RoundedCornerShape(0.dp)
    if (fraction == null) {
        LinearProgressIndicator(modifier = modifier.clip(shape), color = color, trackColor = track)
    } else {
        // A short glide between two values; the bar never runs ahead of the numbers by more than this
        val shown by animateFloatAsState(fraction.coerceIn(0f, 1f), tween(300), label = "syncBar")
        Box(modifier.clip(shape).background(track)) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(shown).background(color, if (round) shape else RoundedCornerShape(0.dp)))
        }
    }
}

private fun stateIcon(p: TransferProgress, kind: SyncKind): ImageVector = when (SyncProgressRules.barState(p)) {
    SyncBarState.DONE -> Icons.Default.CheckCircle
    SyncBarState.FAILED -> Icons.Default.ErrorOutline
    SyncBarState.STOPPED -> Icons.Default.PauseCircle
    else -> if (kind == SyncKind.MUSIC) Icons.Default.MusicNote else Icons.Default.Map
}

/**
 * One pill: the icon of what is copied, "42 % · 8.3 MB/s · about 4 min left" and a thin bar along the bottom edge.
 * The line drops the speed, then the time, when the pill is too narrow for them.
 */
@Composable
private fun CompactPill(
    p: TransferProgress,
    kind: SyncKind,
    modifier: Modifier,
    colors: SyncProgressColors,
    sizes: SyncCompactSizes,
    text: SyncProgressText,
    readout: SyncReadout,
    onClick: (() -> Unit)?,
) {
    val state = SyncProgressRules.barState(p)
    val hint = stringResource(R.string.sync_progress_card_open)
    val name = stringResource(if (kind == SyncKind.MUSIC) R.string.sync_progress_card_music else R.string.sync_progress_card_regions)
    val description = "$name: ${readout.description}"
    val tap = if (onClick != null) {
        Modifier.clickable(role = Role.Button, onClickLabel = hint, onClick = onClick)
    } else {
        Modifier
    }
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .height(sizes.heightDp.dp)
            .semantics(mergeDescendants = true) { contentDescription = description },
        shape = RoundedCornerShape(percent = 50),
        color = colors.container,
        contentColor = colors.text,
        border = colors.border,
        shadowElevation = 4.dp,
    ) {
        Box(tap.clearAndSetSemantics { }) {
            Row(
                Modifier.fillMaxWidth().fillMaxHeight().padding(horizontal = sizes.paddingDp.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    stateIcon(p, kind),
                    contentDescription = null,
                    tint = barColor(state, colors),
                    modifier = Modifier.size(sizes.iconDp.dp),
                )
                BoxWithConstraints(Modifier.weight(1f).padding(start = (sizes.paddingDp / 2f).dp)) {
                    val style = TextStyle(fontSize = fixedSp(sizes.textDp), fontFeatureSettings = "tnum")
                    val measurer = rememberTextMeasurer()
                    val room = constraints.maxWidth.toFloat()
                    // From the fullest line to the shortest; the first that fits is shown
                    val lines = listOf(
                        text.line(p, kind, readout.speed, readout.etaSeconds, withAmount = false, withSpeed = true),
                        text.line(p, kind, readout.speed, readout.etaSeconds, withAmount = false, withSpeed = false),
                        text.line(p, kind, null, null, withAmount = false, withSpeed = false),
                    ).distinct()
                    val line = SyncProgressRules.firstThatFits(lines, room) { measurer.measure(it, style, maxLines = 1).size.width.toFloat() }.orEmpty()
                    val percentText = SyncProgressRules.percent(p)?.takeIf { p.phase == TransferPhase.COPYING }?.let { text.percent(it) }
                    Text(
                        buildAnnotatedString {
                            // The percentage leads and is bold; the rest is the calmer second read
                            if (percentText != null && line.startsWith(percentText)) {
                                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(percentText) }
                                withStyle(SpanStyle(color = colors.subText)) { append(line.removePrefix(percentText)) }
                            } else {
                                append(line)
                            }
                        },
                        style = style,
                        color = if (state == SyncBarState.FAILED) colors.error else colors.text,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            SyncBar(
                fraction = SyncProgressRules.barFraction(p),
                color = barColor(state, colors),
                track = colors.track,
                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(sizes.barDp.dp),
                round = false,
            )
        }
    }
}

// ---- Previews ------------------------------------------------------------------------------------------------------

private fun previewProgress(phase: TransferPhase = TransferPhase.COPYING, speed: Double? = 8.3 * 1024 * 1024) = TransferProgress(
    phase = phase,
    filesDone = 120,
    filesTotal = 300,
    bytesDone = 1_546_188_226L,
    bytesTotal = 3_672_198_349L,
    bytesTotalKnown = true,
    bytesPerSecond = speed,
    etaSeconds = 256,
    currentFiles = listOf("Album/CD 1/07 A long song name.mp3", "Album/CD 1/08 Next.mp3", "Other/01.flac", "Other/02.flac"),
    streams = 4,
    ceilingBytesPerSecond = 38.0 * 1024 * 1024,
    startedAtMs = 1L,
)

@Preview(widthDp = 640, showBackground = true)
@Composable
private fun SyncProgressBlockPreview() {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SyncProgressBlock(previewProgress(), SyncKind.MUSIC, caption = "Automatic sync")
        SyncProgressBlock(previewProgress(speed = 0.0), SyncKind.MUSIC)
        SyncProgressBlock(previewProgress(TransferPhase.FAILED), SyncKind.MUSIC, reason = "Cannot reach the server")
        SyncProgressBlock(previewProgress(TransferPhase.LISTING).copy(bytesDone = 0, bytesTotal = 0, filesTotal = 0), SyncKind.MUSIC)
    }
}

@Preview(widthDp = 360, showBackground = true)
@Composable
private fun SyncProgressPillPreview() {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SyncProgressBlock(previewProgress(), SyncKind.MUSIC, variant = SyncProgressVariant.COMPACT)
        SyncProgressBlock(previewProgress(TransferPhase.DONE), SyncKind.REGIONS, variant = SyncProgressVariant.COMPACT)
    }
}
