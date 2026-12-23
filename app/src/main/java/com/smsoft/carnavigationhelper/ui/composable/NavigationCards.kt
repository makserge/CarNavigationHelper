package com.smsoft.carnavigationhelper.ui.composable

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.EvStation
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Route
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.nav.ArrowKind
import com.smsoft.carnavigationhelper.nav.ExitSigns
import com.smsoft.carnavigationhelper.nav.Lane
import com.smsoft.carnavigationhelper.nav.LaneDirection
import com.smsoft.carnavigationhelper.nav.LaneGuidance
import com.smsoft.carnavigationhelper.nav.LayoutMode
import com.smsoft.carnavigationhelper.nav.Maneuver
import com.smsoft.carnavigationhelper.nav.ManeuverArrow
import com.smsoft.carnavigationhelper.nav.NavFormat
import com.smsoft.carnavigationhelper.nav.NavLayout
import com.smsoft.carnavigationhelper.nav.NavMetrics
import com.smsoft.carnavigationhelper.nav.NavState
import com.smsoft.carnavigationhelper.nav.NavUiLogic
import com.smsoft.carnavigationhelper.nav.NavWants
import com.smsoft.carnavigationhelper.nav.NavigationState
import com.smsoft.carnavigationhelper.nav.NoticeKind
import com.smsoft.carnavigationhelper.nav.RectDp
import com.smsoft.carnavigationhelper.nav.RoadShields
import com.smsoft.carnavigationhelper.nav.Route
import com.smsoft.carnavigationhelper.nav.ScreenDp
import com.smsoft.carnavigationhelper.nav.Shield
import com.smsoft.carnavigationhelper.nav.ShieldKind
import com.smsoft.carnavigationhelper.nav.ev.EvNotice
import com.smsoft.carnavigationhelper.nav.ev.EvPhase
import com.smsoft.carnavigationhelper.nav.ev.EvSpeech
import com.smsoft.carnavigationhelper.nav.ev.EvTripState
import com.smsoft.carnavigationhelper.nav.ev.isReplanPill
import com.smsoft.carnavigationhelper.nav.events.ClosureStatus
import com.smsoft.carnavigationhelper.nav.events.RoadEventType
import com.smsoft.carnavigationhelper.nav.events.EventMarkerIcon
import com.smsoft.carnavigationhelper.nav.events.EventMarkers
import com.smsoft.carnavigationhelper.nav.events.EventFilter
import com.smsoft.carnavigationhelper.ui.map.RoadEventMarkerIcons
import com.smsoft.carnavigationhelper.ui.theme.LocalNight
import com.smsoft.carnavigationhelper.nav.events.RouteEvent
import com.smsoft.carnavigationhelper.ui.screen.main.NowPlayingUi
import java.text.DateFormat
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.delay

/** Colours of the info elements (ETA bar, speed, buttons, pills): white with dark text by day, near black by night. */
internal data class CardColors(val background: Color, val strip: Color, val text: Color, val subText: Color)

@Composable
internal fun cardColors(): CardColors =
    if (LocalNight.current) CardColors(Color(0xFF14181D), Color(0xFF262D36), Color.White, Color(0xFFC3CBD5))
    else CardColors(Color.White, Color(0xFFE8EDF2), Color(0xFF10151A), Color(0xFF4A5560))

/**
 * Colours of a full screen in the look of the cards (the player): the cards and round buttons keep [cardColors], the
 * screen behind them is the light grey of the strips by day and the near black of the settings rail by night. The
 * accent is the light blue of the settings on the dark colours and the blue of the road pill on the light ones.
 */
internal data class ScreenColors(
    val background: Color,
    val card: Color,
    val text: Color,
    val subText: Color,
    /** The part of a progress bar that is not filled. */
    val track: Color,
    val accent: Color,
    val onAccent: Color,
    val error: Color,
    /** Thin outline of cards and buttons at night (as the turn card has), none by day. */
    val border: BorderStroke?,
)

@Composable
internal fun screenColors(): ScreenColors {
    val cards = cardColors()
    return if (LocalNight.current) {
        ScreenColors(
            Color(0xFF0D1014), cards.background, cards.text, cards.subText, cards.strip,
            Color(0xFF33CCFF), Color(0xFF06222E), Color(0xFFFF6B6B), BorderStroke(1.dp, Color(0xFF46505C)),
        )
    } else {
        ScreenColors(
            cards.strip, cards.background, cards.text, cards.subText, Color(0xFFC3CBD5),
            RoadPillBlue, Color.White, StopRed, null,
        )
    }
}

/**
 * The turn card is pure black with white content by day and by night (like the Waze card); at night it gets a thin
 * outline, so it stands out from the dark map.
 */
@Composable
private fun turnCardColors(): CardColors = CardColors(Color.Black, Color(0xFF2E343C), Color.White, Color(0xFFD5DBE2))

/** The street name of the turn card and the word "then": the light blue of the Waze card. */
private val StreetBlue = Color(0xFF5BC8F5)

/** The pill with the name of the current road under the car. */
private val RoadPillBlue = Color(0xFF1F8FC4)

/** The speed bubble is dark by day and by night (Waze style). */
private val SpeedDark = Color(0xFF1E2228)

private val StopRed = Color(0xFFD32F2F)
private val EventAmber = Color(0xFFFFB300)
private val ExitGreen = Color(0xFF00843D)

/**
 * A text size that is exactly [sizeDp] dp high on the screen: the sizes of [NavMetrics] already hold the (damped)
 * system font scale, so it must not be applied a second time.
 */
@Composable
internal fun fixedSp(sizeDp: Float): TextUnit = with(LocalDensity.current) { sizeDp.dp.toSp() }

/** Places [content] at [rect] of the full-screen overlay. */
@Composable
internal fun Slot(
    rect: RectDp,
    modifier: Modifier = Modifier,
    contentAlignment: Alignment = Alignment.TopStart,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(
        modifier.absoluteOffset(rect.left.dp, rect.top.dp).size(rect.width.dp, rect.height.dp),
        contentAlignment = contentAlignment,
        content = content,
    )
}

@Composable
private fun arrowLabel(kind: ArrowKind, exitCount: Int): String = when (kind) {
    ArrowKind.STRAIGHT -> stringResource(R.string.navui_arrow_straight)
    ArrowKind.SLIGHT_LEFT -> stringResource(R.string.navui_arrow_slight_left)
    ArrowKind.LEFT -> stringResource(R.string.navui_arrow_left)
    ArrowKind.SHARP_LEFT -> stringResource(R.string.navui_arrow_sharp_left)
    ArrowKind.SLIGHT_RIGHT -> stringResource(R.string.navui_arrow_slight_right)
    ArrowKind.RIGHT -> stringResource(R.string.navui_arrow_right)
    ArrowKind.SHARP_RIGHT -> stringResource(R.string.navui_arrow_sharp_right)
    ArrowKind.UTURN_LEFT -> stringResource(R.string.navui_arrow_uturn_left)
    ArrowKind.UTURN_RIGHT -> stringResource(R.string.navui_arrow_uturn_right)
    ArrowKind.ROUNDABOUT ->
        if (exitCount > 0) stringResource(R.string.navui_arrow_roundabout_exit, exitCount)
        else stringResource(R.string.navui_arrow_roundabout)
    ArrowKind.MERGE -> stringResource(R.string.navui_arrow_merge)
    ArrowKind.EXIT_LEFT -> stringResource(R.string.navui_arrow_exit_left)
    ArrowKind.EXIT_RIGHT -> stringResource(R.string.navui_arrow_exit_right)
    ArrowKind.DESTINATION -> stringResource(R.string.navui_arrow_destination)
    ArrowKind.START -> stringResource(R.string.navui_arrow_start)
}

@Composable
private fun turnCardBorder(): BorderStroke? =
    if (LocalNight.current) BorderStroke(1.dp, Color(0xFF46505C)) else null

/** What the street line of the turn card shows: the signs in front and the name. */
private class TurnStreet(val badgeNumber: String?, val shields: List<Shield>, val text: String, val full: String)

private fun turnStreet(maneuver: Maneuver?): TurnStreet {
    val street = ManeuverArrow.streetLine(maneuver)
    // At most two road signs, so the name keeps its room
    val shields = RoadShields.of(maneuver).take(2)
    val badge = ExitSigns.badgeOf(maneuver)
    // Refs are drawn as signs and the exit number as a small green sign; the name next to them is the street, and
    // for an exit without a street name the toward text of the exit sign
    val plain = if (shields.isNotEmpty()) RoadShields.plainStreet(maneuver).orEmpty() else street
    val text = when {
        badge != null && maneuver?.streetNames?.none { it.isNotBlank() } == true -> badge.toward.orEmpty()
        plain.isNotEmpty() -> plain
        else -> badge?.toward.orEmpty()
    }
    // A long name may wrap after a hyphen or a slash, not in the middle of a word
    val wrappable = text.replace("-", "-\u200B").replace("/", "/\u200B")
    return TurnStreet(badge?.number, shields, wrappable, street)
}

/** Lines the street name of the turn card needs beside its signs (1 or 2), for [NavLayout.navSlots]. */
@Composable
private fun turnStreetLines(maneuver: Maneuver?, metrics: NavMetrics): Int {
    val street = turnStreet(maneuver)
    val exit = street.badgeNumber?.let { stringResource(R.string.limits_exit_number, it) }
    val signs = listOfNotNull(exit) + street.shields.map { it.text }
    // A sign: its text with the padding of the chip, and the gap after it
    val signsDp = signs.sumOf { ((it.length * 0.6f + 0.8f) * metrics.shieldTextDp + 6f * metrics.scale).toDouble() }.toFloat()
    return NavLayout.streetLines(street.text, metrics, signsDp)
}

/**
 * The turn card (top left on the wide car screen, across the top in portrait), Waze style: pure black with rounded
 * corners. The large arrow at the left, next to it the distance in white bold and below the distance the road signs,
 * the exit number and the street (or "toward") name in light blue bold, on up to [streetLines] lines. With
 * [following] a thin divider and the "then" row at the bottom: "then", the small arrow of the maneuver after this
 * one and its street. It fills its slot and never grows: long names end with an ellipsis.
 */
@Composable
fun TurnCard(
    nav: NavState,
    maneuver: Maneuver?,
    metrics: NavMetrics,
    modifier: Modifier = Modifier,
    streetLines: Int = 1,
    /** The maneuver right after this one, null for no "then" row. */
    following: ManeuverArrow.Following? = null,
    /** Lanes of the road before the maneuver (already filtered by [LaneGuidance.visible]); null for no lane row. */
    lanes: List<Lane>? = null,
) {
    val colors = turnCardColors()
    val s = metrics.scale
    val kind = ManeuverArrow.kindOf(maneuver?.type ?: 8)
    val exit = maneuver?.roundaboutExitCount ?: 0
    val distance = NavFormat.distanceText(nav.distanceToManeuverMeters)
    val street = turnStreet(maneuver)
    val cd = stringResource(R.string.navui_card_cd, arrowLabel(kind, exit), distance, street.full)
    Surface(
        modifier = modifier.fillMaxSize(),
        shape = RoundedCornerShape((20f * s).dp),
        color = colors.background,
        border = turnCardBorder(),
        shadowElevation = 6.dp,
    ) {
        Column {
            Row(
                Modifier
                    .weight(1f)
                    .semantics(mergeDescendants = true) { contentDescription = cd }
                    .padding(horizontal = (12f * s).dp, vertical = NavLayout.turnCardPaddingDp(metrics).dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ManeuverArrowIcon(kind, exit, colors.text, colors.background, size = metrics.turnArrowDp.dp)
                Spacer(Modifier.width((10f * s).dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
                    Text(
                        distance,
                        color = colors.text,
                        fontSize = fixedSp(metrics.turnDistanceTextDp),
                        lineHeight = fixedSp(NavLayout.lineHeightDp(metrics.turnDistanceTextDp)),
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false,
                    )
                    // The signs stand in front of the first line of the name
                    Row(verticalAlignment = Alignment.Top) {
                        val signTop = ((NavLayout.lineHeightDp(metrics.turnStreetTextDp) - metrics.shieldTextDp * 1.2f - 2f) / 2f)
                            .coerceAtLeast(0f).dp
                        if (street.badgeNumber != null) {
                            SignChip(
                                stringResource(R.string.limits_exit_number, street.badgeNumber), ExitGreen, Color.White, Color.White,
                                metrics.shieldTextDp, Modifier.padding(top = signTop),
                            )
                            Spacer(Modifier.width((6f * s).dp))
                        }
                        for (shield in street.shields) {
                            ShieldView(shield, Modifier.padding(top = signTop), textDp = metrics.shieldTextDp)
                            Spacer(Modifier.width((6f * s).dp))
                        }
                        if (street.text.isNotEmpty()) {
                            Text(
                                street.text,
                                color = StreetBlue,
                                fontSize = fixedSp(metrics.turnStreetTextDp),
                                lineHeight = fixedSp(NavLayout.lineHeightDp(metrics.turnStreetTextDp)),
                                fontWeight = FontWeight.Bold,
                                maxLines = streetLines.coerceIn(1, 2),
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                        }
                    }
                }
            }
            if (lanes != null) {
                Box(Modifier.fillMaxWidth().height(1.dp).background(colors.strip))
                LaneRow(lanes, metrics, Modifier.height((NavLayout.laneRowHeightDp(metrics) - 1f).dp))
            }
            if (following != null) {
                Box(Modifier.fillMaxWidth().height(1.dp).background(colors.strip))
                ThenRow(following, metrics, Modifier.height((metrics.thenHeightDp - 1f).dp))
            }
        }
    }
}

/**
 * The "then" row at the bottom of the turn card when the following maneuver is close: "then" in light blue, the
 * small arrow of that maneuver and, with room, its street.
 */
@Composable
private fun ThenRow(following: ManeuverArrow.Following, metrics: NavMetrics, modifier: Modifier = Modifier) {
    val colors = turnCardColors()
    val s = metrics.scale
    val kind = ManeuverArrow.kindOf(following.maneuver.type)
    val exit = following.maneuver.roundaboutExitCount
    val cd = stringResource(R.string.navui_then_cd, arrowLabel(kind, exit), NavFormat.distanceText(following.gapMeters))
    val street = following.maneuver.streetNames.firstOrNull { it.isNotBlank() }
        ?: following.maneuver.towardNames.firstOrNull { it.isNotBlank() }
    Row(
        modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = cd }.padding(horizontal = (16f * s).dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(R.string.navui_then).lowercase(),
            color = StreetBlue,
            fontSize = fixedSp(metrics.thenTextDp),
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            softWrap = false,
        )
        Spacer(Modifier.width((10f * s).dp))
        ManeuverArrowIcon(kind, exit, colors.text, colors.background, size = metrics.thenArrowDp.dp)
        if (street != null) {
            Spacer(Modifier.width((10f * s).dp))
            Text(
                street,
                color = colors.subText,
                fontSize = fixedSp(metrics.thenTextDp),
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/** Replaces the turn card while the car is off the route: the same compact dark row. */
@Composable
fun ReroutingCard(metrics: NavMetrics, modifier: Modifier = Modifier) {
    val colors = turnCardColors()
    val s = metrics.scale
    val text = stringResource(R.string.navui_rerouting)
    Surface(
        modifier = modifier.fillMaxSize().semantics(mergeDescendants = true) { contentDescription = text },
        shape = RoundedCornerShape((20f * s).dp),
        color = colors.background,
        border = turnCardBorder(),
        shadowElevation = 6.dp,
    ) {
        Row(Modifier.padding(horizontal = (16f * s).dp), verticalAlignment = Alignment.CenterVertically) {
            androidx.compose.material3.CircularProgressIndicator(
                Modifier.size((44f * s).dp), color = colors.text, strokeWidth = (5f * s).dp,
            )
            Spacer(Modifier.width((14f * s).dp))
            Text(
                text,
                color = colors.text,
                fontSize = fixedSp(metrics.turnStreetTextDp * 1.1f),
                lineHeight = fixedSp(metrics.turnStreetTextDp * 1.3f),
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * The card after the arrival. [flat] draws only the content, for use inside a container that already is a surface
 * (the banner), so no card sits inside a card.
 */
@Composable
fun ArrivedCard(modifier: Modifier = Modifier, flat: Boolean = false) {
    val colors = turnCardColors()
    val text = stringResource(R.string.nav_arrived)
    if (flat) {
        val onSurface = MaterialTheme.colorScheme.onSurface
        Row(
            modifier.fillMaxWidth().padding(vertical = 2.dp)
                .semantics(mergeDescendants = true) { contentDescription = text },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ManeuverArrowIcon(ArrowKind.DESTINATION, 0, onSurface, MaterialTheme.colorScheme.surface, size = 44.dp)
            Spacer(Modifier.width(12.dp))
            Text(text, color = onSurface, fontSize = 24.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold)
        }
        return
    }
    Surface(
        modifier = modifier.fillMaxWidth().semantics(mergeDescendants = true) { contentDescription = text },
        shape = RoundedCornerShape(16.dp),
        color = colors.background,
        shadowElevation = 6.dp,
    ) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            ManeuverArrowIcon(ArrowKind.DESTINATION, 0, colors.text, colors.background, size = 44.dp)
            Spacer(Modifier.width(12.dp))
            Text(text, color = colors.text, fontSize = 24.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold)
        }
    }
}

/** What the one pill under the turn card shows. [action] with [onClick] makes the whole pill a button. */
private class NoticeUi(
    val icon: ImageVector,
    val tint: Color,
    val text: String,
    val cd: String,
    val action: String? = null,
    val onClick: (() -> Unit)? = null,
)

/**
 * A small single-line pill under the turn card (road event or EV line): an icon and a text with an ellipsis. With an
 * action the whole pill is one button, with a touch area of at least 48 dp.
 */
@Composable
private fun NoticePill(ui: NoticeUi, metrics: NavMetrics, modifier: Modifier = Modifier) {
    val colors = cardColors()
    val s = metrics.scale
    val click = ui.onClick
    Box(
        modifier
            .fillMaxSize()
            .then(
                if (click != null) Modifier.clickable(role = Role.Button, onClickLabel = ui.action, onClick = click) else Modifier
            )
            .semantics(mergeDescendants = true) { contentDescription = ui.cd },
        contentAlignment = Alignment.CenterStart,
    ) {
        Surface(
            modifier = Modifier.height(metrics.pillHeightDp.dp),
            shape = RoundedCornerShape(percent = 50),
            color = colors.background,
            shadowElevation = 4.dp,
        ) {
            Row(
                Modifier.padding(start = (14f * s).dp, end = (if (ui.action != null) 6f else 16f).times(s).dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(ui.icon, contentDescription = null, tint = ui.tint, modifier = Modifier.size(metrics.pillIconDp.dp))
                Spacer(Modifier.width((9f * s).dp))
                Text(
                    ui.text,
                    color = colors.text,
                    fontSize = fixedSp(metrics.pillTextDp),
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (ui.action != null) {
                    Spacer(Modifier.width((8f * s).dp))
                    Text(
                        ui.action,
                        color = MaterialTheme.colorScheme.onPrimary,
                        fontSize = fixedSp(metrics.pillTextDp),
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier
                            .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(percent = 50))
                            .padding(horizontal = (12f * s).dp, vertical = (6f * s).dp),
                    )
                }
            }
        }
    }
}

private fun evReplanNotice(ev: EvTripState?): EvNotice? =
    ev?.takeIf { it.phase == EvPhase.NAVIGATING }?.notices?.firstOrNull { it.isReplanPill }

/** True when the EV trip has a line to show: the next charging stop, a replan notice or the stop itself. */
private fun evHasLine(ev: EvTripState?): Boolean =
    ev != null && ((ev.phase == EvPhase.AT_STOP && ev.nextStop != null) ||
        (ev.phase == EvPhase.NAVIGATING && (ev.nextStop != null || evReplanNotice(ev) != null)))

@Composable
private fun noticeUi(kind: NoticeKind?, roadEvent: RouteEvent?, progressMeters: Double, ev: EvTripState?, onEvContinue: () -> Unit): NoticeUi? {
    val stop = ev?.nextStop
    val evTint = MaterialTheme.colorScheme.primary
    return when (kind) {
        null -> null
        NoticeKind.ROAD_EVENT -> roadEvent?.let {
            val label = roadEventLabel(it, progressMeters)
            NoticeUi(Icons.Default.Warning, if (it.event.type == RoadEventType.CLOSURE) StopRed else EventAmber, label, label)
        }
        NoticeKind.EV_NEXT_STOP -> stop?.let {
            val d = ev?.nextStopDistanceM?.let { m -> NavFormat.distanceText(m) } ?: ""
            val name = EvSpeech.stopName(it)
            NoticeUi(
                Icons.Default.EvStation, evTint, if (d.isEmpty()) name else "$name · $d",
                stringResource(R.string.ev_banner_next, name, d).trimEnd(',', ' '),
            )
        }
        NoticeKind.EV_REPLAN -> evReplanNotice(ev)?.let {
            val text = com.smsoft.carnavigationhelper.ui.ev.noticeText(it)
            NoticeUi(Icons.Default.EvStation, evTint, text, text)
        }
        NoticeKind.EV_AT_STOP -> stop?.let {
            val text = stringResource(
                R.string.ev_banner_at_stop, EvSpeech.stopName(it),
                (it.departureSocFrac * 100).roundToInt(), it.chargeMinutes.roundToInt().coerceAtLeast(1),
            )
            NoticeUi(Icons.Default.EvStation, evTint, text, text, stringResource(R.string.ev_continue), onEvContinue)
        }
    }
}

/**
 * Raises the Material text styles to sizes that read on the map from the driver's seat for [content] (banners, the
 * start dialog, the search and the sheets over the map): 20 sp body on the car screen and nothing below 18 sp, times
 * [scale] (the interface scale of [NavMetrics]).
 */
@Composable
fun NavTextScale(wide: Boolean, scale: Float = 1f, content: @Composable () -> Unit) {
    val k = scale.coerceIn(0.85f, 1.5f)
    val body = if (wide) 20f else 18f
    val base = MaterialTheme.typography
    fun TextStyle.sized(sp: Float, weight: FontWeight? = null) =
        copy(fontSize = (sp * k).sp, lineHeight = (sp * k * 1.25f).sp, fontWeight = weight ?: fontWeight)
    MaterialTheme(
        typography = base.copy(
            headlineSmall = base.headlineSmall.sized(body + 8),
            titleLarge = base.titleLarge.sized(body + 6, FontWeight.SemiBold),
            titleMedium = base.titleMedium.sized(body + 2, FontWeight.SemiBold),
            titleSmall = base.titleSmall.sized(body, FontWeight.SemiBold),
            bodyLarge = base.bodyLarge.sized(body),
            bodyMedium = base.bodyMedium.sized(body),
            bodySmall = base.bodySmall.sized(maxOf(18f, body - 2)),
            labelLarge = base.labelLarge.sized(body, FontWeight.SemiBold),
            labelMedium = base.labelMedium.sized(maxOf(18f, body - 2)),
            labelSmall = base.labelSmall.sized(maxOf(18f, body - 2)),
        ),
        content = content,
    )
}

private enum class MenuMode { CLOSED, MENU, EVENTS }

/**
 * Everything over the map while navigating, placed by [NavLayout.navSlots] (pure, unit-tested, no overlaps), on the
 * wide screen as on the driving screen of Waze: the turn card at the top left with its "Then" tab and at most one
 * notice pill under it, the ETA bar at the bottom left with the speed bubble and the limit sign above it, and the
 * informer pill in the bottom row. Road events are markers on the map; a tap on one shows its card here
 * ([selectedEventId]). The column of round buttons at the right edge (settings, player, minimise; recenter and zoom
 * below them come from the map layer) is always there, as on the idle map. A tap on the ETA bar opens the menu with
 * the actions of the trip (stop, mute, events, overview).
 */
@Composable
fun NavigationOverlay(
    state: NavigationState.Navigating,
    mode: LayoutMode,
    screen: ScreenDp,
    speedKmh: Int?,
    /** Posted speed limit in km/h at the car's position, null when unknown (then no sign is shown). */
    limitKmh: Int?,
    showArrival: Boolean,
    onToggleArrival: () -> Unit,
    onStop: () -> Unit,
    onSettings: () -> Unit,
    /** Road events ahead on the route, nearest first. */
    events: List<RouteEvent>,
    muted: Boolean,
    onToggleMute: () -> Unit,
    onMarkQuiet: () -> Unit = {},
    onPlayer: () -> Unit,
    onCollapse: () -> Unit,
    /** The loaded track, null when the informer is off or nothing is loaded. */
    nowPlaying: NowPlayingUi?,
    /** State of an EV trip, null when none runs. */
    ev: EvTripState?,
    onEvContinue: () -> Unit,
    /** True while the follow camera is paused (the user moved the map or looks at the overview). */
    followPaused: Boolean,
    onOverview: () -> Unit,
    onRecenter: () -> Unit,
    /** False while a sheet covers the top (EV planning): the turn card column is not drawn then. */
    showTurnColumn: Boolean = true,
    /** The road event whose marker was tapped on the map, null for none. */
    selectedEventId: String? = null,
    /** Closes the road event card (a tap on it, or its time is up). */
    onCloseEvent: () -> Unit = {},
) {
    val nav = state.nav
    val metrics = NavLayout.metrics(mode, screen)
    val wide = mode == LayoutMode.WIDE_LANDSCAPE
    val following = if (nav.offRoute) null else ManeuverArrow.following(state.route.maneuvers, nav.maneuverIndex)
    // The event whose beginning (or, inside it, whose end) comes next, not simply the one that started first
    val roadEvent = EventFilter.next(events, nav.progressMeters)
    // Inside any stretch the road event notice keeps its place before the other notices, as it always did
    val roadEventMeters = EventFilter.noticeMeters(events, nav.progressMeters)
    val kind = NavLayout.noticeKind(
        roadEventMeters = roadEventMeters,
        evAtStop = ev?.phase == EvPhase.AT_STOP && ev.nextStop != null,
        evHasNextStop = ev?.phase == EvPhase.NAVIGATING && ev.nextStop != null,
        evNextStopMeters = ev?.nextStopDistanceM,
        evReplanNotice = evReplanNotice(ev) != null,
    )
    // The card of a tapped marker; it goes when the event is passed or no longer published
    val selected = EventMarkers.find(events, selectedEventId)
    // The card names its event itself: the pill about the same event goes and the card moves up into its place
    val cardOnNoticeEvent = selected != null && selected.event.identifier == roadEvent?.event?.identifier
    val notice = noticeUi(kind, roadEvent, nav.progressMeters, ev, onEvContinue)
        .takeIf { NavLayout.noticeShow(kind, cardOnNoticeEvent, menuOpen = false).pill }
    // The road the car is on: the street of the maneuver it has passed. Its pill sits under the car, so it only
    // shows while the camera follows the car
    val roadName = state.route.maneuvers.getOrNull(nav.maneuverIndex - 1)?.streetNames?.firstOrNull { it.isNotBlank() }
        ?.takeIf { !nav.offRoute && !followPaused }
    val laneHint = LaneGuidance.visible(state.maneuver, nav.distanceToManeuverMeters, nav.offRoute)
    val slots = NavLayout.navSlots(
        mode, screen,
        NavWants(
            lanes = laneHint != null,
            then = following != null, notice = notice != null, informer = nowPlaying != null,
            streetLines = if (nav.offRoute) 1 else turnStreetLines(state.maneuver, metrics),
            roadName = roadName != null,
        ),
        metrics,
    )
    val eventCardSlot = selected?.let { NavLayout.eventCard(mode, screen, slots, metrics) }
    var menu by rememberSaveable { mutableStateOf(MenuMode.CLOSED) }
    // The menu repeats the next road event only when the map does not show it beside the menu already
    val eventLineSlot = if (cardOnNoticeEvent) eventCardSlot else slots.noticePill.takeIf { showTurnColumn && notice != null }
    val menuEventLine = NavLayout.noticeShow(
        kind, cardOnNoticeEvent, menuOpen = menu != MenuMode.CLOSED,
        eventOnMap = eventLineSlot != null && !eventLineSlot.intersects(slots.panel),
    ).menuEventLine
    Box(Modifier.fillMaxSize()) {
        if (showTurnColumn) {
            Slot(slots.turnCard) {
                if (nav.offRoute) ReroutingCard(metrics)
                else TurnCard(
                    nav, state.maneuver, metrics, streetLines = slots.streetLines, following = following.takeIf { slots.thenRow != null },
                    lanes = laneHint.takeIf { slots.laneRow != null },
                )
            }
            val noticeSlot = slots.noticePill
            if (noticeSlot != null && notice != null) Slot(noticeSlot) { NoticePill(notice, metrics) }
        }
        Slot(slots.speed) { SpeedCluster(speedKmh, limitKmh, metrics) }
        val roadSlot = slots.roadPill
        if (roadSlot != null && roadName != null) Slot(roadSlot, contentAlignment = Alignment.TopCenter) { RoadPill(roadName, metrics) }
        // Portrait: the song title is a pill of its own. Wide: it is the right part of the bar (EtaBar)
        if (!wide) slots.informer?.let { rect ->
            if (nowPlaying != null) {
                // The touch area is at least 48 dp high, the pill inside keeps its height
                val grow = ((NavLayout.MAP_MIN_TOUCH_DP - rect.height) / 2f).coerceAtLeast(0f)
                // Width change at the trip start: from the idle width (never wider than the room), centred in the room
                val w = rememberAnimatedSongWidth(rect.width, minOf(metrics.informerMaxWidthDp, rect.width))
                val cx = (rect.left + rect.right) / 2f
                Slot(RectDp(cx - w / 2f, rect.top - grow, cx + w / 2f, rect.bottom + grow), contentAlignment = Alignment.Center) {
                    NowPlayingInformer(nowPlaying, metrics, onPlayer)
                }
            }
        }
        LaunchedEffect(selectedEventId, selected == null) {
            if (selectedEventId == null) return@LaunchedEffect
            if (selected == null) {
                onCloseEvent()
                return@LaunchedEffect
            }
            delay(NavLayout.EVENT_CARD_AUTO_CLOSE_MS)
            onCloseEvent()
        }
        if (selected != null && eventCardSlot != null) {
            Slot(eventCardSlot) {
                RoadEventCard(selected, nav.progressMeters, metrics, onClose = onCloseEvent)
            }
        }
        // Wide: the menu opens above the bar, which stays. Portrait: the menu is a sheet in the place of the bar and
        // shows the trip values in its header, so the bar goes meanwhile
        if (wide || menu == MenuMode.CLOSED) {
            Slot(slots.eta, contentAlignment = Alignment.CenterStart) {
                EtaBar(
                    nav, showArrival, metrics, widthDp = slots.eta.width,
                    onOpen = { menu = MenuMode.MENU },
                    song = nowPlaying.takeIf { wide }, songWidthDp = slots.informer?.width ?: 0f, songFromDp = metrics.informerMaxWidthDp,
                    onPlayer = onPlayer,
                )
            }
        }
        // Settings, player and minimise: the same round buttons at the same place as on the idle map, always there.
        // Recenter and zoom below them are drawn by the map layer (MapControlsSpec), as on the idle map.
        if (slots.buttonCount > 0) {
            val size = slots.buttonDp.dp
            val playerCd = stringResource(R.string.player)
            Slot(slots.buttons) {
                Column(verticalArrangement = Arrangement.spacedBy(slots.columnGapDp.dp)) {
                    if (slots.buttonCount >= 1) SettingsMapButton(onSettings, size)
                    if (slots.buttonCount >= 2) PlayerButton(playerCd, onPlayer, size)
                    if (slots.buttonCount >= 3) CollapseButton(onCollapse, size)
                }
            }
        }
    }
    if (menu != MenuMode.CLOSED) {
        NavMenuPanel(
            mode = menu,
            onMode = { menu = it },
            rect = slots.panel,
            wide = wide,
            metrics = metrics,
            nav = nav,
            showArrival = showArrival,
            onToggleArrival = onToggleArrival,
            onStop = onStop,
            onSettings = onSettings,
            events = events,
            showEventLine = menuEventLine,
            muted = muted,
            onToggleMute = onToggleMute,
            onMarkQuiet = onMarkQuiet,
            onPlayer = onPlayer,
            onCollapse = onCollapse,
            columnButtons = slots.buttonCount,
            ev = ev.takeIf { evHasLine(it) },
            onEvContinue = onEvContinue,
            followPaused = followPaused,
            onOverview = onOverview,
            onRecenter = onRecenter,
        )
    }
}

private class EtaTexts(val values: List<String>, val cdArgs: List<String>)

@Composable
private fun etaTexts(nav: NavState, showArrival: Boolean): EtaTexts {
    val dateFormat = remember { DateFormat.getTimeInstance(DateFormat.SHORT) }
    val arrival = NavUiLogic.arrivalClock(System.currentTimeMillis(), nav.timeRemainingSeconds, dateFormat)
    // "~" marks a time that includes a guess by event type
    val left = (if (nav.etaEstimated) "~" else "") + NavUiLogic.remainingTimeText(nav.timeRemainingSeconds)
    val distance = NavFormat.distanceText(nav.distanceRemainingMeters)
    return EtaTexts(
        if (showArrival) listOf(arrival, left, distance) else listOf(left, arrival, distance),
        listOf(arrival, left, distance),
    )
}

/**
 * The bar along the bottom, Waze style (white by day, dark at night; on the wide screen from the left edge to the
 * button column). At the left the round menu button, then the arrival time large and bold, the time left and the
 * distance (the setting can swap the first two; 12 or 24 hours as the system is set). All three values in one line
 * when they fit, else the two smaller ones in two lines beside the large one ([NavLayout.fitEta]). A tap on this part
 * opens the menu. With [song] and room for it ([songWidthDp]) the right part shows the song that is loaded in the
 * player; a tap on it opens the player.
 */
@Composable
private fun EtaBar(
    nav: NavState,
    showArrival: Boolean,
    metrics: NavMetrics,
    widthDp: Float,
    onOpen: () -> Unit,
    song: NowPlayingUi? = null,
    songWidthDp: Float = 0f,
    /** Width of the song part without a trip; the part grows from it to [songWidthDp] when the bar appears. */
    songFromDp: Float = songWidthDp,
    onPlayer: () -> Unit = {},
) {
    val colors = cardColors()
    val s = metrics.scale
    val texts = etaTexts(nav, showArrival)
    val cd = stringResource(R.string.navui_eta_cd, texts.cdArgs[0], texts.cdArgs[1], texts.cdArgs[2])
    val pad = 8f * s
    val button = (metrics.etaHeightDp - 2 * pad).coerceAtLeast(32f)
    val gap = 9f * s
    val showSong = song != null && songWidthDp > 0f
    // The song part is the slot of the layout: all the room the trip elements leave (SongInformerWidth), up to the right end of the bar
    val songTarget = if (showSong) songWidthDp else 0f
    // The text sizes are fitted to the final width; only the song part animates (the trip values are clipped meanwhile)
    val songPart = if (showSong) rememberAnimatedSongWidth(songTarget, minOf(songFromDp, songTarget)) else 0f
    val fit = NavLayout.fitEta(
        texts.values,
        widthDp - songTarget - pad - button - 2 * gap - pad,
        metrics.etaPrimaryTextDp.roundToInt(), metrics.etaSecondaryTextDp.roundToInt(), gap,
        minSp = (NavLayout.MAP_MIN_TEXT_SP * metrics.scale * metrics.textFactor).roundToInt(),
    )
    Surface(
        modifier = Modifier.fillMaxSize(),
        shape = RoundedCornerShape((22f * s).dp),
        color = colors.background,
        border = turnCardBorder(),
        shadowElevation = 6.dp,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clipToBounds()
                    .clickable(role = Role.Button, onClick = onOpen)
                    .semantics(mergeDescendants = true) { contentDescription = cd }
                    .padding(start = pad.dp, end = pad.dp),
                horizontalArrangement = Arrangement.spacedBy(gap.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // The round menu button at the left end
                Box(Modifier.size(button.dp).background(colors.strip, CircleShape), contentAlignment = Alignment.Center) {
                    Icon(Icons.Default.Menu, contentDescription = null, tint = colors.text, modifier = Modifier.size((button * 0.54f).dp))
                }
                @Composable
                fun value(i: Int) {
                    val sp = (if (i == 0) fit.primarySp else fit.secondarySp).toFloat()
                    Text(
                        texts.values[i],
                        color = if (i == 0) colors.text else colors.subText,
                        fontSize = fixedSp(sp),
                        lineHeight = fixedSp(NavLayout.lineHeightDp(sp)),
                        fontWeight = if (i == 0) FontWeight.Bold else FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                    )
                }

                @Composable
                fun divider(heightDp: Float) {
                    Box(Modifier.width(2.dp).height(heightDp.dp).background(colors.strip))
                }
                value(0)
                if (fit.stacked) {
                    divider(metrics.etaHeightDp * 0.6f)
                    Column(verticalArrangement = Arrangement.Center) {
                        value(1)
                        value(2)
                    }
                } else {
                    divider(metrics.etaHeightDp * 0.4f)
                    value(1)
                    divider(metrics.etaHeightDp * 0.4f)
                    value(2)
                }
            }
            if (showSong) {
                val songCd = stringResource(
                    R.string.now_playing_cd, listOf(song!!.title, song.artist).filter { it.isNotEmpty() }.joinToString(", "),
                )
                val hint = stringResource(R.string.now_playing_open_player)
                Box(Modifier.width(2.dp).height((metrics.etaHeightDp * 0.5f).dp).background(colors.strip))
                Row(
                    Modifier
                        .width(songPart.dp)
                        .fillMaxHeight()
                        .clickable(role = Role.Button, onClickLabel = hint, onClick = onPlayer)
                        .semantics(mergeDescendants = true) { contentDescription = "$songCd. $hint" }
                        .padding(start = (12f * s).dp, end = (16f * s).dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        Icons.Default.MusicNote, contentDescription = null, tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(metrics.pillIconDp.dp),
                    )
                    Text(
                        songText(song.title, song.artist, colors.text),
                        color = colors.text,
                        fontSize = fixedSp(metrics.informerTextDp),
                        fontWeight = FontWeight.Normal,
                        maxLines = 1,
                        softWrap = false,
                        // Too long: the line scrolls sideways (after a short pause) instead of being cut off
                        overflow = TextOverflow.Clip,
                        modifier = Modifier.weight(1f).basicMarquee(iterations = Int.MAX_VALUE, initialDelayMillis = 1500, velocity = 40.dp).padding(start = (8f * s).dp),
                    )
                }
            }
        }
    }
}

/** The name of the road the car is on: a blue pill under the car (Waze style), as wide as the name needs. */
@Composable
private fun RoadPill(name: String, metrics: NavMetrics) {
    val s = metrics.scale
    Surface(
        modifier = Modifier.height(metrics.roadPillHeightDp.dp).clearAndSetSemantics { },
        shape = RoundedCornerShape(percent = 50),
        color = RoadPillBlue,
        shadowElevation = 4.dp,
    ) {
        Box(Modifier.padding(horizontal = (16f * s).dp), contentAlignment = Alignment.Center) {
            Text(
                name,
                color = Color.White,
                fontSize = fixedSp(metrics.pillTextDp),
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** One big action of the menu: an icon above a short label. [cd] is the full description for screen readers. */
@Composable
private fun MenuTile(
    icon: ImageVector,
    label: String,
    cd: String,
    metrics: NavMetrics,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    background: Color? = null,
    content: Color? = null,
    badge: Int = 0,
    /** Width of the tile in dp when it is known: a label that is too long for it gets a smaller type. */
    widthDp: Float = Float.NaN,
) {
    val colors = cardColors()
    val s = metrics.scale
    Surface(
        onClick = onClick,
        modifier = modifier.height(metrics.panelTileDp.dp).semantics(mergeDescendants = true) { contentDescription = cd },
        shape = RoundedCornerShape((16f * s).dp),
        color = background ?: colors.strip,
    ) {
        Column(
            Modifier.padding(horizontal = (4f * s).dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Box {
                Icon(icon, contentDescription = null, tint = content ?: colors.text, modifier = Modifier.size((28f * s).dp))
                if (badge > 0) {
                    Text(
                        if (badge > 9) "9+" else badge.toString(),
                        color = Color.White,
                        fontSize = fixedSp(15f * s),
                        lineHeight = fixedSp(18f * s),
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .absoluteOffset(x = (18f * s).dp, y = (-5f * s).dp)
                            .background(StopRed, CircleShape)
                            .padding(horizontal = (6f * s).dp),
                    )
                }
            }
            // Long labels ("Einstellungen") get a smaller type, so they fit a third of the panel (not below 80 %)
            val room = widthDp - 10f * s
            val need = NavLayout.estimateWidthDp(label, 1, NavLayout.CHAR_EM_ETA) * metrics.panelTextDp
            val textDp = metrics.panelTextDp * (if (room > 0f && need > room) (room / need).coerceAtLeast(0.8f) else 1f)
            Text(
                label,
                color = content ?: colors.text,
                fontSize = fixedSp(textDp),
                lineHeight = fixedSp(textDp * 1.2f),
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/**
 * The menu behind the ETA bar: a panel beside the bar (wide) or a sheet at the bottom (portrait) that leaves the
 * turn card visible. Large actions; the road events list opens inside it. A tap outside closes it, and it closes
 * itself after [NavLayout.MENU_AUTO_CLOSE_MS] without a touch (the events list after
 * [NavLayout.EVENTS_PANEL_AUTO_CLOSE_MS]).
 */
@Composable
private fun NavMenuPanel(
    mode: MenuMode,
    onMode: (MenuMode) -> Unit,
    rect: RectDp,
    wide: Boolean,
    metrics: NavMetrics,
    nav: NavState,
    showArrival: Boolean,
    onToggleArrival: () -> Unit,
    onStop: () -> Unit,
    onSettings: () -> Unit,
    events: List<RouteEvent>,
    /** False while the map shows the next road event beside the menu (its pill or its card): no second copy here. */
    showEventLine: Boolean,
    muted: Boolean,
    onToggleMute: () -> Unit,
    onMarkQuiet: () -> Unit = {},
    onPlayer: () -> Unit,
    onCollapse: () -> Unit,
    /** How many of settings, player and minimise the button column shows (three unless the screen is too low). */
    columnButtons: Int,
    ev: EvTripState?,
    onEvContinue: () -> Unit,
    followPaused: Boolean,
    onOverview: () -> Unit,
    onRecenter: () -> Unit,
) {
    val colors = cardColors()
    val s = metrics.scale
    val close = { onMode(MenuMode.CLOSED) }
    var touches by remember { mutableIntStateOf(0) }
    LaunchedEffect(mode, touches) {
        delay(if (mode == MenuMode.EVENTS) NavLayout.EVENTS_PANEL_AUTO_CLOSE_MS else NavLayout.MENU_AUTO_CLOSE_MS)
        close()
    }
    Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { close() } }) {
        // It grows from the bottom: above the bar it came from (wide) or in its place (portrait)
        Slot(rect, contentAlignment = if (wide) Alignment.BottomStart else Alignment.BottomCenter) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    // Every touch inside restarts the auto-close timer; taps on the panel itself do not close it
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                awaitPointerEvent(PointerEventPass.Initial)
                                touches++
                            }
                        }
                    }
                    .pointerInput(Unit) { detectTapGestures { } },
                shape = RoundedCornerShape((20f * s).dp),
                color = colors.background,
                shadowElevation = 8.dp,
            ) {
                val gap = (8f * s).dp
                val pad = 12f * s
                // Three tiles share a row
                val tileWidth = (rect.width - 2 * pad - 2 * 8f * s) / 3f
                Column(
                    Modifier.verticalScroll(rememberScrollState()).padding(pad.dp),
                    verticalArrangement = Arrangement.spacedBy(gap),
                ) {
                    val texts = etaTexts(nav, showArrival)
                    // Header: the trip values (a tap swaps arrival and time left) or the list title, and Close
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (mode == MenuMode.EVENTS) {
                            Text(
                                stringResource(R.string.navui_events),
                                color = colors.text,
                                fontSize = fixedSp(metrics.panelTextDp * 1.15f),
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f).padding(start = (4f * s).dp),
                            )
                        } else {
                            val barCd = stringResource(R.string.navui_bar_cd, texts.cdArgs[0], texts.cdArgs[1], texts.cdArgs[2])
                            Box(
                                Modifier
                                    .weight(1f)
                                    .heightIn(min = NavLayout.MAP_MIN_TOUCH_DP.dp)
                                    .clickable(role = Role.Button, onClick = onToggleArrival)
                                    .semantics(mergeDescendants = true) { contentDescription = barCd }
                                    .padding(start = (4f * s).dp),
                                contentAlignment = Alignment.CenterStart,
                            ) {
                                Text(
                                    texts.values.joinToString(" · "),
                                    color = colors.text,
                                    fontSize = fixedSp(metrics.panelTextDp * 1.06f),
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        BarButton(
                            Icons.Default.Close, stringResource(R.string.navui_close), close,
                            maxOf(NavLayout.MAP_MIN_TOUCH_DP, 56f * s).dp, colors.strip, colors.text,
                        )
                    }
                    if (mode == MenuMode.EVENTS) {
                        RoadEventsList(events, nav.progressMeters, metrics)
                    } else {
                        // The lines that may not have a pill on the map right now: the next road event and the EV trip
                        EventFilter.next(events, nav.progressMeters)?.takeIf { showEventLine }?.let { event ->
                            MenuInfoLine(
                                Icons.Default.Warning,
                                if (event.event.type == RoadEventType.CLOSURE) StopRed else EventAmber,
                                roadEventLabel(event, nav.progressMeters),
                                metrics,
                            )
                        }
                        if (ev != null) {
                            androidx.compose.runtime.CompositionLocalProvider(
                                androidx.compose.material3.LocalContentColor provides colors.text,
                            ) {
                                NavTextScale(wide = true, scale = s) {
                                    Column(Modifier.padding(horizontal = (4f * s).dp)) {
                                        com.smsoft.carnavigationhelper.ui.ev.EvBannerLines(ev) { onEvContinue(); close() }
                                    }
                                }
                            }
                        }
                        MenuTile(
                            Icons.Default.Close, stringResource(R.string.nav_stop), stringResource(R.string.nav_stop), metrics,
                            onClick = { close(); onStop() },
                            modifier = Modifier.fillMaxWidth(), background = StopRed, content = Color.White,
                        )
                        // One row of three big tiles
                        Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                            MenuTile(
                                if (muted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                                stringResource(if (muted) R.string.navui_menu_unmute else R.string.navui_menu_mute),
                                stringResource(if (muted) R.string.navui_unmute else R.string.navui_mute),
                                metrics, onClick = onToggleMute, modifier = Modifier.weight(1f),
                                background = if (muted) StopRed else null, content = if (muted) Color.White else null,
                                widthDp = tileWidth,
                            )
                            MenuTile(
                                Icons.Default.Warning, stringResource(R.string.navui_menu_events),
                                stringResource(R.string.navui_events_count, events.size), metrics,
                                onClick = { onMode(MenuMode.EVENTS) }, modifier = Modifier.weight(1f),
                                badge = events.size, widthDp = tileWidth,
                            )
                            if (followPaused) {
                                MenuTile(
                                    Icons.Default.MyLocation, stringResource(R.string.navui_menu_recenter),
                                    stringResource(R.string.navui_recenter), metrics,
                                    onClick = { close(); onRecenter() }, modifier = Modifier.weight(1f),
                                    widthDp = tileWidth,
                                )
                            } else {
                                MenuTile(
                                    Icons.Default.Route, stringResource(R.string.navui_menu_overview),
                                    stringResource(R.string.navui_overview_cd), metrics,
                                    onClick = { close(); onOverview() }, modifier = Modifier.weight(1f),
                                    widthDp = tileWidth,
                                )
                            }
                        }
                        // Audio test (2026-12-10): marks the last prompt as too quiet in the audio log
                        MenuTile(
                            Icons.Default.Warning, stringResource(R.string.mark_quiet), stringResource(R.string.mark_quiet), metrics,
                            onClick = { onMarkQuiet() }, modifier = Modifier.fillMaxWidth(),
                        )
                        // Settings, player and minimise are in the button column at the right edge. Only on a screen
                        // too low for all three the missing ones are here, so they stay reachable (column order:
                        // settings, player, minimise)
                        if (columnButtons < 3) {
                            Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                                if (columnButtons < 2) {
                                    MenuTile(
                                        Icons.Default.MusicNote, stringResource(R.string.player), stringResource(R.string.player), metrics,
                                        onClick = { close(); onPlayer() }, modifier = Modifier.weight(1f),
                                    )
                                }
                                MenuTile(
                                    ImageVector.vectorResource(R.drawable.ic_collapse), stringResource(R.string.navui_menu_minimise),
                                    stringResource(R.string.collapse_app), metrics,
                                    onClick = { close(); onCollapse() }, modifier = Modifier.weight(1f),
                                )
                                if (columnButtons < 1) {
                                    MenuTile(
                                        Icons.Default.Settings, stringResource(R.string.settings), stringResource(R.string.settings), metrics,
                                        onClick = { close(); onSettings() }, modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MenuInfoLine(icon: ImageVector, tint: Color, text: String, metrics: NavMetrics) {
    val colors = cardColors()
    val s = metrics.scale
    Row(Modifier.padding(horizontal = (4f * s).dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(metrics.pillIconDp.dp))
        Spacer(Modifier.width((8f * s).dp))
        Text(
            text,
            color = colors.text,
            fontSize = fixedSp(metrics.panelTextDp),
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** A round button inside a panel. */
@Composable
private fun BarButton(icon: ImageVector, cd: String, onClick: () -> Unit, size: Dp, background: Color, tint: Color) {
    Box(
        Modifier
            .size(size)
            .background(background, CircleShape)
            .clickable(role = Role.Button, onClickLabel = cd, onClick = onClick)
            .semantics { contentDescription = cd },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(size * 0.5f))
    }
}

/** A round button over the map. [badge] above zero shows a red count at the top right corner. */
@Composable
fun NavRoundButton(
    icon: ImageVector,
    cd: String,
    onClick: () -> Unit,
    size: Dp,
    modifier: Modifier = Modifier,
    badge: Int = 0,
    /** Highlighted state: red with a white icon. */
    alert: Boolean = false,
    tint: Color? = null,
) {
    val colors = cardColors()
    Box(modifier.size(size)) {
        Surface(
            onClick = onClick,
            modifier = Modifier.fillMaxSize().semantics { contentDescription = cd },
            shape = CircleShape,
            color = if (alert) StopRed else colors.background,
            shadowElevation = 4.dp,
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    icon,
                    contentDescription = null,
                    tint = if (alert) Color.White else tint ?: colors.text,
                    modifier = Modifier.size(size * 0.5f),
                )
            }
        }
        if (badge > 0) {
            Box(
                Modifier.align(Alignment.TopEnd).size(size * 0.4f).background(StopRed, CircleShape).clearAndSetSemantics { },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    if (badge > 9) "9+" else badge.toString(),
                    color = Color.White,
                    fontSize = fixedSp(size.value * 0.26f),
                    lineHeight = fixedSp(size.value * 0.3f),
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                )
            }
        }
    }
}

/** Opens the player screen: a music note in the primary colour, so it stands out from the grey buttons. */
@Composable
fun PlayerButton(cd: String, onClick: () -> Unit, size: Dp, modifier: Modifier = Modifier) {
    NavRoundButton(
        icon = Icons.Default.MusicNote,
        cd = cd,
        onClick = onClick,
        size = size,
        modifier = modifier,
        tint = MaterialTheme.colorScheme.primary,
    )
}

/**
 * Collapses the app to the small floating button (the app goes to the background, navigation and music go on). Its icon
 * is a window that shrinks into a small one at the corner (not the car, which is the vehicle screen).
 */
@Composable
fun CollapseButton(onClick: () -> Unit, size: Dp, modifier: Modifier = Modifier) {
    NavRoundButton(
        icon = ImageVector.vectorResource(R.drawable.ic_collapse),
        cd = stringResource(R.string.collapse_app),
        onClick = onClick,
        size = size,
        modifier = modifier,
    )
}

/** Opens the settings screen: the gear at the top of the button column, on the idle map and while navigating. */
@Composable
fun SettingsMapButton(onClick: () -> Unit, size: Dp, modifier: Modifier = Modifier) {
    NavRoundButton(
        icon = Icons.Default.Settings,
        cd = stringResource(R.string.settings),
        onClick = onClick,
        size = size,
        modifier = modifier,
    )
}

/** "Roadworks in 3 km", or "Roadworks, 2 km left" while the car is inside the stretch. */
@Composable
fun roadEventLabel(event: RouteEvent, progressMeters: Double): String {
    val status = NavUiLogic.roadEventStatus(event.distanceAlongMeters, event.endAlongMeters, progressMeters)
    val type = event.event.type
    val base = roadEventBaseLabel(event, status, type)
    val note = when (event.closureStatus) {
        ClosureStatus.REROUTED -> R.string.road_event_closure_rerouted
        ClosureStatus.NO_ALTERNATIVE -> R.string.road_event_closure_no_alt
        ClosureStatus.WARNING_ONLY -> R.string.road_event_closure_warn_only
        null -> return base
    }
    return base + " (" + stringResource(note) + ")"
}

@Composable
private fun roadEventBaseLabel(event: RouteEvent, status: NavUiLogic.RoadEventStatus, type: RoadEventType): String {
    return when (status) {
        is NavUiLogic.RoadEventStatus.Inside -> stringResource(
            when (type) {
                RoadEventType.ROADWORKS -> R.string.road_event_roadworks_left
                RoadEventType.WARNING -> R.string.road_event_warning_left
                RoadEventType.CLOSURE -> R.string.road_event_closure_left
            },
            NavFormat.distanceText(status.leftMeters),
        )
        is NavUiLogic.RoadEventStatus.Ahead -> stringResource(
            when (type) {
                RoadEventType.ROADWORKS -> R.string.road_event_roadworks
                RoadEventType.WARNING -> R.string.road_event_warning
                RoadEventType.CLOSURE -> R.string.road_event_closure
            },
            NavFormat.distanceText(status.meters),
        )
    }
}

/**
 * The compact card of a tapped road event marker: type and distance ahead in bold, the road, a short description.
 * A tap on it closes it.
 */
@Composable
private fun RoadEventCard(event: RouteEvent, progressMeters: Double, metrics: NavMetrics, onClose: () -> Unit) {
    val colors = cardColors()
    val s = metrics.scale
    val text = metrics.pillTextDp
    val label = roadEventLabel(event, progressMeters)
    val description = event.event.subtitle.ifBlank { event.event.description.firstOrNull { it.isNotBlank() }.orEmpty() }
    val cd = stringResource(R.string.road_event_card_cd, listOf(label, event.event.title, description).filter { it.isNotBlank() }.joinToString(", "))
    val icon = EventMarkers.iconFor(event.event)
    val closeLabel = stringResource(R.string.road_event_card_close)
    Surface(
        onClick = onClose,
        modifier = Modifier.fillMaxSize().semantics(mergeDescendants = true) {
            contentDescription = cd
            onClick(label = closeLabel) { onClose(); true }
        },
        shape = RoundedCornerShape((18f * s).dp),
        color = colors.background,
        shadowElevation = 8.dp,
    ) {
        Row(Modifier.padding(horizontal = (14f * s).dp, vertical = (10f * s).dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size((44f * s).dp)
                    .background(Color(RoadEventMarkerIcons.fill(icon, LocalNight.current)), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Default.Warning, contentDescription = null,
                    tint = if (icon == EventMarkerIcon.HAZARD) Color(0xFF1A1A1A) else Color.White,
                    modifier = Modifier.size((26f * s).dp),
                )
            }
            Spacer(Modifier.width((12f * s).dp))
            Column(Modifier.weight(1f)) {
                Text(
                    label, color = colors.text, fontSize = fixedSp(text), lineHeight = fixedSp(text * 1.2f),
                    fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                if (event.event.title.isNotBlank()) {
                    Text(
                        event.event.title, color = colors.text, fontSize = fixedSp(text * 0.95f), lineHeight = fixedSp(text * 1.16f),
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                if (description.isNotBlank()) {
                    Text(
                        description, color = colors.subText, fontSize = fixedSp(text * 0.9f), lineHeight = fixedSp(text * 1.1f),
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** The road events ahead inside the menu: type with distance in bold, title and place below. */
@Composable
private fun RoadEventsList(events: List<RouteEvent>, progressMeters: Double, metrics: NavMetrics) {
    val colors = cardColors()
    val s = metrics.scale
    val text = metrics.panelTextDp
    if (events.isEmpty()) {
        Text(
            stringResource(R.string.navui_events_none),
            color = colors.subText,
            fontSize = fixedSp(text),
            modifier = Modifier.padding(horizontal = (4f * s).dp, vertical = (8f * s).dp),
        )
        return
    }
    Column(Modifier.padding(horizontal = (4f * s).dp), verticalArrangement = Arrangement.spacedBy((10f * s).dp)) {
        // Licence attribution of the sources that delivered these events, and the note about estimates in the ETA
        val attributions = events.mapNotNull { it.event.attribution }.distinct()
        for (event in events) {
            Row(verticalAlignment = Alignment.Top) {
                Icon(
                    Icons.Default.Warning,
                    contentDescription = null,
                    tint = if (event.event.type == RoadEventType.CLOSURE) StopRed else EventAmber,
                    modifier = Modifier.padding(top = (2f * s).dp).size((28f * s).dp),
                )
                Spacer(Modifier.width((12f * s).dp))
                Column {
                    Text(
                        roadEventLabel(event, progressMeters),
                        color = colors.text,
                        fontSize = fixedSp(text * 1.06f),
                        lineHeight = fixedSp(text * 1.3f),
                        fontWeight = FontWeight.Bold,
                    )
                    if (event.event.title.isNotBlank()) {
                        Text(
                            event.event.title, color = colors.text, fontSize = fixedSp(text * 0.95f),
                            lineHeight = fixedSp(text * 1.2f), maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (event.event.subtitle.isNotBlank()) {
                        Text(
                            event.event.subtitle, color = colors.subText, fontSize = fixedSp(text * 0.9f),
                            lineHeight = fixedSp(text * 1.14f), maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        if (events.any { it.event.impact != null }) {
            Text(stringResource(R.string.navui_events_estimate_note), color = colors.subText, fontSize = fixedSp(text * 0.85f))
        }
        for (a in attributions) {
            Text(stringResource(R.string.navui_events_attribution, a), color = colors.subText, fontSize = fixedSp(text * 0.8f))
        }
    }
}

/**
 * The current speed in a round bubble above the ETA bar with the speed limit sign (only when [limitKmh] is known)
 * attached to it: the sign overlaps the right edge of the bubble at its top.
 */
@Composable
fun SpeedCluster(speedKmh: Int?, limitKmh: Int?, metrics: NavMetrics, modifier: Modifier = Modifier) {
    Box(modifier.size(metrics.speedClusterDp.dp, metrics.speedBubbleDp.dp)) {
        SpeedBubble(speedKmh, limitKmh, metrics, Modifier.align(Alignment.BottomStart))
        if (limitKmh != null && limitKmh > 0) {
            SpeedLimitSign(limitKmh, Modifier.align(Alignment.TopEnd), size = metrics.limitSignDp.dp)
        }
    }
}

/** German style speed limit sign: white disc, red ring, black number. */
@Composable
fun SpeedLimitSign(limitKmh: Int, modifier: Modifier = Modifier, size: Dp = 46.dp) {
    val cd = stringResource(R.string.limits_sign_cd, limitKmh)
    val text = limitKmh.toString()
    Box(
        modifier
            .size(size)
            .semantics(mergeDescendants = true) { contentDescription = cd }
            .background(Color.White, CircleShape)
            .border(size * 0.11f, Color(0xFFD32F2F), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        val textDp = size.value * if (text.length >= 3) 0.4f else 0.46f
        Text(
            text,
            color = Color.Black,
            fontSize = fixedSp(textDp),
            lineHeight = fixedSp(textDp * 1.1f),
            fontWeight = FontWeight.Bold,
            maxLines = 1,
        )
    }
}

/** A small sign inside the street line: rounded rectangle with a border. */
@Composable
private fun SignChip(text: String, background: Color, content: Color, border: Color, textDp: Float, modifier: Modifier = Modifier) {
    Text(
        text,
        color = content,
        fontSize = fixedSp(textDp),
        lineHeight = fixedSp(textDp * 1.2f),
        fontWeight = FontWeight.Bold,
        maxLines = 1,
        softWrap = false,
        textAlign = TextAlign.Center,
        modifier = modifier
            .background(background, RoundedCornerShape(4.dp))
            .border(1.dp, border, RoundedCornerShape(4.dp))
            .padding(horizontal = (textDp * 0.4f).dp, vertical = 1.dp),
    )
}

/** A German road sign for a reference: Autobahn blue, Bundesstrasse yellow, Landesstrasse dark, Europastrasse green. */
@Composable
fun ShieldView(shield: Shield, modifier: Modifier = Modifier, textDp: Float = 14f) {
    val (bg, fg, border) = when (shield.kind) {
        ShieldKind.AUTOBAHN -> Triple(Color(0xFF0050A0), Color.White, Color.White)
        ShieldKind.BUNDESSTRASSE -> Triple(Color(0xFFFFD500), Color.Black, Color.Black)
        ShieldKind.LANDESSTRASSE -> Triple(Color(0xFF2B2F36), Color.White, Color.White)
        ShieldKind.KREISSTRASSE -> Triple(Color.White, Color.Black, Color.Black)
        ShieldKind.EUROPASTRASSE -> Triple(Color(0xFF00843D), Color.White, Color.White)
    }
    SignChip(shield.text, bg, fg, border, textDp, modifier)
}

/**
 * The current speed in a round bubble, dark with a white number by day and by night (Waze style). Amber or red over
 * the posted limit, but only when [limitKmh] is known.
 */
@Composable
fun SpeedBubble(speedKmh: Int?, limitKmh: Int?, metrics: NavMetrics, modifier: Modifier = Modifier) {
    val colors = cardColors()
    val state = NavUiLogic.speedState(speedKmh, limitKmh)
    val bg = when (state) {
        NavUiLogic.SpeedState.NORMAL -> SpeedDark
        NavUiLogic.SpeedState.WARN -> Color(0xFFFFB300)
        NavUiLogic.SpeedState.OVER -> Color(0xFFD32F2F)
    }
    val fg = when (state) {
        NavUiLogic.SpeedState.NORMAL -> Color.White
        NavUiLogic.SpeedState.WARN -> Color(0xFF10151A)
        NavUiLogic.SpeedState.OVER -> Color.White
    }
    val cd = if (speedKmh != null) stringResource(R.string.navui_speed_cd, speedKmh) else null
    Surface(
        modifier = modifier
            .size(metrics.speedBubbleDp.dp)
            .then(if (cd != null) Modifier.semantics(mergeDescendants = true) { contentDescription = cd } else Modifier),
        shape = CircleShape,
        color = bg,
        border = BorderStroke(2.dp, Color(0xFF4A535F)),
        shadowElevation = 6.dp,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Text(
                speedKmh?.toString() ?: "--",
                color = fg,
                fontSize = fixedSp(metrics.speedTextDp),
                lineHeight = fixedSp(metrics.speedTextDp * 1.05f),
                fontWeight = FontWeight.Bold,
                maxLines = 1,
            )
            Text(
                stringResource(R.string.navui_speed_unit),
                color = fg,
                fontSize = fixedSp(metrics.speedUnitTextDp),
                lineHeight = fixedSp(metrics.speedUnitTextDp * 1.1f),
                maxLines = 1,
            )
        }
    }
}

/** A turn arrow drawn with a Canvas path (no image assets). The card background is for the hole of the destination pin. */
@Composable
fun ManeuverArrowIcon(kind: ArrowKind, exitCount: Int, color: Color, background: Color, size: Dp, modifier: Modifier = Modifier) {
    Box(modifier.size(size), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(size)) { drawArrow(kind, exitCount, color, background) }
        if (kind == ArrowKind.ROUNDABOUT) {
            val label = ManeuverArrow.roundaboutLabel(exitCount)
            if (label.isNotEmpty()) {
                // The ring centre is at 52% of the height
                Text(
                    label,
                    color = color,
                    fontSize = (size.value * 0.2f).sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = size * 0.04f),
                )
            }
        }
    }
}

// Drawing in a 100 x 100 box. [left] mirrors the shape.
private fun DrawScope.drawArrow(kind: ArrowKind, exitCount: Int, color: Color, background: Color) {
    val s = this.size.minDimension / 100f
    fun o(x: Float, y: Float) = Offset(x * s, y * s)
    val stroke = Stroke(width = 11f * s, cap = StrokeCap.Round, join = StrokeJoin.Round)
    val faint = color.copy(alpha = 0.4f)

    fun line(points: List<Offset>, c: Color = color) {
        val p = Path()
        points.forEachIndexed { i, pt -> if (i == 0) p.moveTo(pt.x, pt.y) else p.lineTo(pt.x, pt.y) }
        drawPath(p, c, style = stroke)
    }

    // A filled head with its tip 18 units ahead of [base] in the direction (dx, dy)
    fun head(base: Offset, dx: Float, dy: Float) {
        val len = hypot(dx, dy)
        val ux = dx / len
        val uy = dy / len
        val px = -uy
        val py = ux
        val apex = Offset(base.x + ux * 18f * s, base.y + uy * 18f * s)
        val a = Offset(base.x + px * 19f * s, base.y + py * 19f * s)
        val b = Offset(base.x - px * 19f * s, base.y - py * 19f * s)
        val p = Path().apply { moveTo(apex.x, apex.y); lineTo(a.x, a.y); lineTo(b.x, b.y); close() }
        drawPath(p, color, style = Fill)
    }

    fun turn(angleDeg: Int) {
        val sign = if (angleDeg < 0) -1f else 1f
        val a = Math.toRadians(kotlin.math.abs(angleDeg).toDouble())
        val dx = sign * sin(a).toFloat()
        val dy = -cos(a).toFloat()
        val corner = o(50f, 62f)
        val end = Offset(corner.x + dx * 26f * s, corner.y + dy * 26f * s)
        line(listOf(o(50f, 95f), corner, end))
        head(end, dx, dy)
    }

    when (kind) {
        ArrowKind.STRAIGHT -> {
            line(listOf(o(50f, 95f), o(50f, 30f)))
            head(o(50f, 30f), 0f, -1f)
        }
        ArrowKind.SLIGHT_LEFT, ArrowKind.LEFT, ArrowKind.SHARP_LEFT,
        ArrowKind.SLIGHT_RIGHT, ArrowKind.RIGHT, ArrowKind.SHARP_RIGHT -> turn(kind.angleDeg)
        ArrowKind.UTURN_LEFT, ArrowKind.UTURN_RIGHT -> {
            val m = if (kind == ArrowKind.UTURN_RIGHT) -1f else 1f // left: up the right side, down the left side
            fun x(v: Float) = if (m > 0) v else 100f - v
            val p = Path().apply {
                moveTo(x(66f) * s, 95f * s)
                lineTo(x(66f) * s, 42f * s)
                cubicTo(x(66f) * s, 10f * s, x(34f) * s, 10f * s, x(34f) * s, 42f * s)
                lineTo(x(34f) * s, 64f * s)
            }
            drawPath(p, color, style = stroke)
            head(o(x(34f), 64f), 0f, 1f)
        }
        ArrowKind.ROUNDABOUT -> {
            val center = o(50f, 52f)
            val r = 20f * s
            drawCircle(color, radius = r, center = center, style = Stroke(width = 8f * s))
            line(listOf(o(50f, 95f), o(50f, 72f)))
            val alpha = Math.toRadians(ManeuverArrow.roundaboutExitAngle(exitCount).toDouble())
            val dx = sin(alpha).toFloat()
            val dy = -cos(alpha).toFloat()
            val p0 = Offset(center.x + dx * r, center.y + dy * r)
            val p1 = Offset(p0.x + dx * 10f * s, p0.y + dy * 10f * s)
            line(listOf(p0, p1))
            head(p1, dx, dy)
        }
        ArrowKind.MERGE -> {
            line(listOf(o(32f, 95f), o(32f, 78f), o(50f, 54f)), faint)
            line(listOf(o(64f, 95f), o(64f, 68f), o(50f, 46f), o(50f, 30f)))
            head(o(50f, 30f), 0f, -1f)
        }
        ArrowKind.EXIT_LEFT, ArrowKind.EXIT_RIGHT -> {
            val m = if (kind == ArrowKind.EXIT_RIGHT) 1f else -1f
            fun x(v: Float) = if (m > 0) v else 100f - v
            line(listOf(o(x(36f), 95f), o(x(36f), 14f)), faint)
            val corner = o(x(36f), 66f)
            val end = o(x(68f), 36f)
            line(listOf(o(x(36f), 95f), corner, end))
            head(end, if (m > 0) 0.73f else -0.73f, -0.68f)
        }
        ArrowKind.DESTINATION -> {
            val pin = Path().apply {
                moveTo(26f * s, 52f * s); lineTo(74f * s, 52f * s); lineTo(50f * s, 94f * s); close()
            }
            drawPath(pin, color, style = Fill)
            drawCircle(color, radius = 26f * s, center = o(50f, 38f))
            drawCircle(background, radius = 10f * s, center = o(50f, 38f))
        }
        ArrowKind.START -> {
            drawCircle(color, radius = 13f * s, center = o(50f, 80f))
            line(listOf(o(50f, 62f), o(50f, 34f)))
            head(o(50f, 34f), 0f, -1f)
        }
    }
}


/**
 * The lane row of the turn card: one cell per lane, left to right, arrows of the lane's directions. The recommended lane has a lighter cell and white
 * arrows (the arrow the route follows in white, the others dimmed), an allowed lane white arrows at 70 %, a wrong lane grey arrows. The card is black by day
 * and by night, so one palette serves both. Cells shrink to fit and the row is not drawn when they would be under 24 dp.
 */
@Composable
private fun LaneRow(lanes: List<Lane>, metrics: NavMetrics, modifier: Modifier = Modifier) {
    val colors = turnCardColors()
    val s = metrics.scale
    val cd = stringResource(R.string.navui_lanes_cd, LaneGuidance.usable(lanes).joinToString(", "), lanes.size)
    androidx.compose.foundation.layout.BoxWithConstraints(modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = cd }, contentAlignment = Alignment.Center) {
        val cell = NavLayout.laneCellDp(lanes.size, maxWidth.value - 16f * s, s) ?: return@BoxWithConstraints
        Row(horizontalArrangement = Arrangement.spacedBy((4f * s).dp), verticalAlignment = Alignment.CenterVertically) {
            for (lane in lanes) {
                val bg = if (lane.recommended) colors.strip else Color.Transparent
                Canvas(Modifier.size(cell.dp, (NavLayout.laneRowHeightDp(metrics) - 6f * s).dp).background(bg, RoundedCornerShape((6f * s).dp))) {
                    drawLaneArrows(lane, Color.White)
                }
            }
        }
    }
}

private val LaneWrongGrey = Color(0xFF6B7480)

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawLaneArrows(lane: Lane, white: Color) {
    val base = when {
        lane.recommended -> white
        lane.allowed -> white.copy(alpha = 0.7f)
        else -> LaneWrongGrey
    }
    val stroke = (size.width * 0.09f).coerceAtLeast(2f)
    val dirs = lane.directions.filter { it != LaneDirection.NONE }
    // The route's arrow last, so it is on top; the other arrows of a recommended lane are dimmed
    for (d in dirs.sortedBy { if (it == lane.useDirection) 1 else 0 }) {
        val color = if (lane.recommended && lane.useDirection != null && d != lane.useDirection) white.copy(alpha = 0.45f) else base
        drawLaneArrow(d, color, stroke, size.width, size.height)
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawLaneArrow(d: LaneDirection, color: Color, stroke: Float, w: Float, h: Float) {
    val cx = w / 2f
    val bottom = h * 0.86f
    val mid = h * 0.52f
    val len = h * 0.36f
    val path = androidx.compose.ui.graphics.Path()
    val tipX: Float
    val tipY: Float
    val angle: Double
    if (d == LaneDirection.REVERSE) {
        // A U: up on the right, over, down on the left
        path.moveTo(cx + w * 0.14f, bottom)
        path.lineTo(cx + w * 0.14f, h * 0.36f)
        path.quadraticTo(cx + w * 0.14f, h * 0.16f, cx, h * 0.16f)
        path.quadraticTo(cx - w * 0.14f, h * 0.16f, cx - w * 0.14f, h * 0.36f)
        tipX = cx - w * 0.14f; tipY = h * 0.46f; angle = 180.0
    } else {
        val a = Math.toRadians(d.angleDeg.toDouble())
        path.moveTo(cx, bottom)
        if (d == LaneDirection.THROUGH) {
            tipX = cx; tipY = h * 0.14f
            path.lineTo(tipX, tipY)
        } else {
            path.lineTo(cx, mid)
            tipX = cx + (Math.sin(a) * len).toFloat(); tipY = mid - (Math.cos(a) * len).toFloat()
            path.lineTo(tipX, tipY)
        }
        angle = d.angleDeg.toDouble()
    }
    drawPath(path, color, style = androidx.compose.ui.graphics.drawscope.Stroke(width = stroke, cap = androidx.compose.ui.graphics.StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round))
    // Arrow head at the tip, pointing along [angle] (0 = up)
    val r = Math.toRadians(angle)
    val hl = stroke * 2.6f
    val dx = Math.sin(r).toFloat(); val dy = -Math.cos(r).toFloat()
    val head = androidx.compose.ui.graphics.Path().apply {
        moveTo(tipX + dx * hl * 0.6f, tipY + dy * hl * 0.6f)
        lineTo(tipX - dx * hl * 0.4f - dy * hl * 0.6f, tipY - dy * hl * 0.4f + dx * hl * 0.6f)
        lineTo(tipX - dx * hl * 0.4f + dy * hl * 0.6f, tipY - dy * hl * 0.4f - dx * hl * 0.6f)
        close()
    }
    drawPath(head, color)
}
