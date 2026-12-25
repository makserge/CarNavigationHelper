package com.smsoft.carnavigationhelper.ui.map

import android.Manifest
import android.content.pm.PackageManager
import LoadingCircleWithText
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.foundation.layout.absoluteOffset
import com.smsoft.carnavigationhelper.ui.composable.NavRoundButton
import com.smsoft.carnavigationhelper.nav.AutoZoom
import com.smsoft.carnavigationhelper.nav.ArrowDeadReckon
import kotlinx.coroutines.withContext
import com.smsoft.carnavigationhelper.nav.CameraLead
import com.smsoft.carnavigationhelper.nav.PositionPrediction
import com.smsoft.carnavigationhelper.nav.FollowCamera
import com.smsoft.carnavigationhelper.nav.FollowState
import com.smsoft.carnavigationhelper.nav.FollowStateMachine
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Remove
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import com.smsoft.carnavigationhelper.nav.NavUiLogic
import com.smsoft.carnavigationhelper.nav.LayoutMode
import com.smsoft.carnavigationhelper.nav.NavLayout
import com.smsoft.carnavigationhelper.nav.RouteProgressShape
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.location.OnCameraTrackingChangedListener
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import android.location.Location
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.data.maps.RegionStore
import com.smsoft.carnavigationhelper.nav.Route
import com.smsoft.carnavigationhelper.nav.RoutePoint
import com.smsoft.carnavigationhelper.ui.composable.bottomOverlayInsets
import com.smsoft.carnavigationhelper.nav.events.RouteEvent
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.SymbolLayer
import com.smsoft.carnavigationhelper.nav.events.EventMarkers
import com.smsoft.carnavigationhelper.nav.events.EventMarkerIcon
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.location.LocationComponentActivationOptions
import org.maplibre.android.location.modes.CameraMode
import org.maplibre.android.location.modes.RenderMode
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style

/**
 * The map that sits behind all screens. Screens that should show it draw transparent, for example the
 * start dialog. It shows every installed region file (offline, from [RegionStore]), in the day or night
 * style of the system, with the own position when the location permission is granted. Without any region
 * file it shows a short note instead of a blank screen.
 */
@Composable
fun MapLayer(
    modifier: Modifier = Modifier,
    route: Route? = null,
    navigating: Boolean = false,
    events: List<RouteEvent> = emptyList(),
    /** Distance driven along [route] in meters: the line behind the car is cut away. */
    progressMeters: Double = 0.0,
    /** Speed in km/h for the zoom of the follow camera, null when unknown. */
    speedKmh: Int? = null,
    /** The last position of the car, GPS bearing and speed: the follow camera is driven from them. */
    position: RoutePoint? = null,
    bearingDeg: Float? = null,
    speedMps: Float? = null,
    /** Wide car screen: the left panel is cut off by the camera padding, the buttons sit on the right edge. */
    wide: Boolean = false,
    /** 3D buildings (fill-extrusion from zoom 15.5); the style is reloaded when this changes. */
    buildings3d: Boolean = true,
    /** Factor for every label size of the map style (from NavLayout.mapLabelScale); the style is reloaded when it changes. */
    labelScale: Float = 1f,
    /** Automatic zoom of the follow camera by speed and distance to the next maneuver. */
    autoZoom: com.smsoft.carnavigationhelper.nav.AutoZoomConfig = com.smsoft.carnavigationhelper.nav.AutoZoomConfig(),
    maneuverDistanceM: Double? = null,
    onLongPress: (RoutePoint) -> Unit = {},
    /** Place and size of the zoom / recenter column (from NavLayout); null draws no buttons. */
    controls: MapControlsSpec? = null,
    /** Lets the navigation menu ask for the route overview and for the return to the car. */
    controller: MapController? = null,
    /** Size of the road event markers relative to [RoadEventMarkerIcons.BASE_DP] (from NavLayout). */
    eventMarkerScale: Float = 1f,
    /** The marker whose card is open (drawn bigger), null for none. */
    selectedEventId: String? = null,
    /** A road event marker was tapped: the identifier of its event. */
    onEventTap: (String) -> Unit = {},
    /** A tap on the map that hit no marker. */
    onMapTap: () -> Unit = {},
    /** Time of the fix [position] came with: the camera glides to it for as long as the fixes are apart. */
    fixTimeMs: Long? = null,
    /** The point of the next maneuver and the name of the street to turn into: a callout bubble on the map. */
    calloutPoint: RoutePoint? = null,
    calloutText: String? = null,
    /** Reports whether no offline map is installed (true) or at least one is (false); false until the folder was looked at. */
    onMapsMissing: (Boolean) -> Unit = {},
    /**
     * No trip runs but the car is driving ([com.smsoft.carnavigationhelper.nav.FreeDriveDetector]): the map behaves as in a trip
     * (heading-up follow camera with tilt and speed zoom, the same car arrow), only without route, events and turn card.
     */
    freeDrive: Boolean = false,
    /** The car is off the route (more than 100 m from the line): the arrow is the real position, not a point moved along the route. */
    offRoute: Boolean = false,
) {
    val followMode = navigating || freeDrive
    val currentOffRoute by rememberUpdatedState(offRoute)
    val currentRoute by rememberUpdatedState(route)
    val currentEvents by rememberUpdatedState(events)
    val currentLongPress by rememberUpdatedState(onLongPress)
    val currentEventTap by rememberUpdatedState(onEventTap)
    val currentMapTap by rememberUpdatedState(onMapTap)
    val currentMarkerScale by rememberUpdatedState(eventMarkerScale)
    val currentSelectedEvent by rememberUpdatedState(selectedEventId)
    val currentControls by rememberUpdatedState(controls)
    val currentCalloutPoint by rememberUpdatedState(calloutPoint)
    val currentCalloutText by rememberUpdatedState(calloutText)
    val currentLabelScale by rememberUpdatedState(labelScale)
    val currentNavigating by rememberUpdatedState(followMode)
    // A route is being followed (not only free driving): the arrow is the position of the navigation
    val currentTrip by rememberUpdatedState(navigating)
    val currentWide by rememberUpdatedState(wide)
    val currentProgress by rememberUpdatedState(progressMeters)
    val currentFixMs by rememberUpdatedState(fixTimeMs)
    val progressShape = remember(route) { route?.let { RouteProgressShape(it.shape) } }
    val currentShape by rememberUpdatedState(progressShape)
    val currentPosition by rememberUpdatedState(position)
    val currentBearing by rememberUpdatedState(bearingDeg)
    val currentSpeedMps by rememberUpdatedState(speedMps)
    val currentSpeedKmh by rememberUpdatedState(speedKmh)
    val currentAutoZoom by rememberUpdatedState(autoZoom)
    val currentManeuverDistance by rememberUpdatedState(maneuverDistanceM)
    // The smoothed automatic zoom applied by the last camera move (NaN = none yet)
    // Starts at the maximum zoom: an app that starts while driving begins close to the car and eases out to the speed zoom
    val appliedZoom = remember { doubleArrayOf(NavUiLogic.IDLE_ZOOM) }
    // 18a: the zoom last given to the camera (NaN = none yet), for the hold at whole zoom levels (AutoZoom.holdTileLevel)
    val cameraZoom = remember { doubleArrayOf(Double.NaN) }
    // The filtered speed for the zoom and the time it was updated (NaN = none yet)
    val zoomSpeed = remember { doubleArrayOf(Double.NaN, Double.NaN) }
    // Times of the last two fixes that moved the camera
    val fixTimes = remember { longArrayOf(-1L, -1L) }
    // The follow camera is driven by this app (not by the location component's tracking mode, which needs a bearing
    // from the GPS). The state machine decides, the code here only moves the camera.
    val follow = remember { FollowStateMachine() }
    var followVersion by remember { mutableIntStateOf(0) }
    fun withFollow(block: FollowStateMachine.() -> Unit) {
        follow.block()
        followVersion++
    }
    val showRecenter = followVersion >= 0 && follow.showRecenter
    // What the zoom buttons added to the speed based zoom, and the time of the last camera move
    val manualZoomOffset = remember { doubleArrayOf(0.0) }
    val lastMoveMs = remember { longArrayOf(-1L) }
    // Camera lead: [speed m/s, time ms, accel m/s2] of the last sample, the last padding applied, and the last snap result
    val speedTrend = remember { doubleArrayOf(Double.NaN, 0.0, 0.0) }
    val lastPadding = remember { arrayOfNulls<Any>(1) }
    val snapCache = remember { arrayOfNulls<Any>(2) }
    // 21a: the smoothed bearing of the follow camera (the arrow keeps the raw bearing)
    val cameraBearing = remember { com.smsoft.carnavigationhelper.nav.BearingSmoother() }
    // Dead reckoning of the arrow along the route: [anchor progress, anchor time ms, displayed progress, last tick ms,
    // lat, lon, bearing, active (1/0), last fix time seen, last progress seen]
    val dr = remember { doubleArrayOf(0.0, 0.0, Double.NaN, 0.0, 0.0, 0.0, 0.0, 0.0, Double.NaN, Double.NaN) }
    val routeDrawn = remember { doubleArrayOf(Double.NaN, 0.0) }
    // The route line in two parts: the short one at the car is set every 2 s, the long rest only every few kilometers
    val routeSplit = remember { com.smsoft.carnavigationhelper.nav.RouteLineSplit() }

    val context = LocalContext.current
    val version by RegionStore.version.collectAsState()
    // The directory listing runs on the IO dispatcher, not during composition
    var loaded by remember { mutableStateOf<Pair<List<java.io.File>, String>?>(null) }
    LaunchedEffect(version) {
        loaded = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            RegionStore.installedFiles(context) to RegionStore.mapsDir(context).absolutePath
        }
    }
    val snapshot = loaded
    if (snapshot == null) {
        // The folder of the maps is being looked at
        Box(modifier.background(MaterialTheme.colorScheme.surface)) { LoadingCircleWithText() }
        return
    }
    val files = snapshot.first
    LaunchedEffect(files.isEmpty()) { onMapsMissing(files.isEmpty()) }

    if (files.isEmpty()) {
        // No text on the empty map: the card of AppNavigation (NoMapsPanel) says it and offers the maps
        Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant))
        return
    }

    val nightWanted = com.smsoft.carnavigationhelper.ui.theme.LocalNight.current
    val hasGlyphs = remember { context.assets.list("glyphs/${MapStyle.FONT}")?.isNotEmpty() == true }
    // A day/night swap reloads the whole style (a 1 MB parse and a full tile re-render): while driving fast it waits for
    // a calmer moment (below ~30 km/h), at most a minute
    var dark by remember { mutableStateOf(nightWanted) }
    LaunchedEffect(nightWanted) {
        var waited = 0
        while (nightWanted != dark && (speedMps ?: 0f) > 8f && waited < 60) { delay(1_000L); waited++ }
        dark = nightWanted
    }
    fun styleFor(d: Boolean) = StyleCache.get(files.map { it.absolutePath }, d, hasGlyphs, buildings3d, labelScale)
    val styleJson = remember(files, dark, hasGlyphs, buildings3d, labelScale) { styleFor(dark) }
    // The other variant is built beside, off the main thread, so the swap does not wait for the generator
    LaunchedEffect(files, dark, hasGlyphs, buildings3d, labelScale) {
        withContext(kotlinx.coroutines.Dispatchers.Default) { styleFor(!dark) }
    }

    val mapView = remember {
        MapLibre.getInstance(context)
        // The car display gets about 30 fps from the encoder, more frames only take CPU from the other views
        MapView(context).apply { setMaximumFps(MAP_MAX_FPS) }
    }
    // 10y: diagnostics for the label flashing hunt (counters, one summary per 10 s; see MapDiag)
    val diag = remember { MapDiag.get(context) }
    val styleInputs = listOf<Any?>(files, dark, hasGlyphs, buildings3d, labelScale)
    val prevStyleInputs = remember { arrayOfNulls<List<Any?>>(1) }
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(2_000L)
            diag.tick()
        }
    }
    val mapHolder = remember { arrayOfNulls<MapLibreMap>(1) }
    // The loading screen covers the map until the style is in and the first picture was drawn (or 12 s passed: never stuck)
    var styleLoaded by remember { mutableStateOf(false) }
    var firstFrame by remember { mutableStateOf(false) }
    var loadTimeout by remember { mutableStateOf(false) }
    val mapReady = (styleLoaded && firstFrame) || loadTimeout
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(12_000L)
        loadTimeout = true
    }
    DisposableEffect(mapView) {
        val listener = MapView.OnDidFinishRenderingMapListener { firstFrame = true }
        mapView.addOnDidFinishRenderingMapListener(listener)
        val styleListener = MapView.OnDidFinishLoadingStyleListener { diag.count(MapDiag.Counter.STYLE_LOADED) }
        val failListener = MapView.OnDidFailLoadingMapListener { msg ->
            diag.count(MapDiag.Counter.LOAD_FAIL)
            if (msg?.contains("glyph", ignoreCase = true) == true || msg?.contains("font", ignoreCase = true) == true) diag.count(MapDiag.Counter.GLYPH_FAIL)
            diag.event("onDidFailLoadingMap: ${msg?.take(160)}")
        }
        val frameListener = MapView.OnDidFinishRenderingFrameListener { fullyRendered, _, _ ->
            diag.count(MapDiag.Counter.FRAMES)
            if (!fullyRendered) diag.count(MapDiag.Counter.TILES_PARTIAL)
        }
        mapView.addOnDidFinishLoadingStyleListener(styleListener)
        mapView.addOnDidFailLoadingMapListener(failListener)
        mapView.addOnDidFinishRenderingFrameListener(frameListener)
        onDispose {
            mapView.removeOnDidFinishRenderingMapListener(listener)
            mapView.removeOnDidFinishLoadingStyleListener(styleListener)
            mapView.removeOnDidFailLoadingMapListener(failListener)
            mapView.removeOnDidFinishRenderingFrameListener(frameListener)
        }
    }
    val longPressSet = remember { booleanArrayOf(false) }
    val lastArrowPos = remember { arrayOfNulls<Any>(2) }
    val arrowMode = remember { arrayOf("") }
    // One eased camera move to the car: tilted, turned to the heading, zoom from the speed. The map padding (left
    // panel, top 30 %) puts the car in the lower middle of the free area.
    // Height of the bar at the bottom in pixels: the car sits above it
    fun mapBottomPx(): Int = ((currentControls?.mapBottomDp ?: 0f) * context.resources.displayMetrics.density).toInt()
    // What the camera sees ahead of the car: from the real view, so the zoom shows the wanted length of road on any
    // screen and with any interface size
    fun zoomView(): com.smsoft.carnavigationhelper.nav.ZoomView {
        val d = context.resources.displayMetrics.density
        val h = mapView.height
        val defaults = com.smsoft.carnavigationhelper.nav.ZoomView()
        if (h <= 0 || d <= 0f) return defaults.copy(latDeg = currentPosition?.lat ?: defaults.latDeg)
        val p = NavLayout.mapPadding(
            if (currentWide) LayoutMode.WIDE_LANDSCAPE else LayoutMode.PORTRAIT, mapView.width, h, true, mapBottomPx(),
        )
        val carY = (p.top + h - p.bottom) / 2f
        val top = (currentControls?.compassTopDp ?: 0f) * d
        return com.smsoft.carnavigationhelper.nav.ZoomView(
            latDeg = currentPosition?.lat ?: defaults.latDeg,
            viewHeightDp = (h / d).toDouble(),
            aheadDp = ((carY - top) / d).toDouble().coerceAtLeast(40.0),
            tiltDeg = NavUiLogic.TILT_DEGREES,
        )
    }
    fun autoZoomNow(): Double {
        // The speed is low-pass filtered, so braking and short bursts do not move the zoom at once
        val now = System.currentTimeMillis()
        val first = zoomSpeed[1].isNaN()
        val dt = if (first) 0.0 else (now - zoomSpeed[1]) / 1000.0
        zoomSpeed[0] = AutoZoom.filteredKmh(zoomSpeed[0].takeUnless { it.isNaN() }, currentSpeedKmh, dt)
        zoomSpeed[1] = now.toDouble()
        val target = AutoZoom.target(zoomSpeed[0], currentManeuverDistance, currentAutoZoom, zoomView())
        // By the clock, not per call: the dead reckoning asks five times a second
        val z = AutoZoom.smooth(appliedZoom[0].takeUnless { it.isNaN() }, target, if (first) 1.0 else dt)
        appliedZoom[0] = z
        return z
    }
    // Driving without a trip: the car arrow and the camera are put on the nearest road of the rendered map (RoadSnap)
    val currentFreeDrive by rememberUpdatedState(freeDrive)
    val roadLayerCache = remember { arrayOfNulls<Pair<Style, Array<String>>>(1) }
    fun roadsNear(m: MapLibreMap, lat: Double, lon: Double): List<List<com.smsoft.carnavigationhelper.nav.RoutePoint>> {
        val style = m.style ?: return emptyList()
        val ids = roadLayerCache[0]?.takeIf { it.first === style }?.second
            ?: style.layers.map { it.id }
                .filter { it.startsWith("road-") && (it.contains("-fill-") || it.startsWith("road-path-")) }
                .toTypedArray().also { roadLayerCache[0] = style to it }
        if (ids.isEmpty()) return emptyList()
        val at = m.projection.toScreenLocation(LatLng(lat, lon))
        val r = 120f * context.resources.displayMetrics.density
        val out = ArrayList<List<com.smsoft.carnavigationhelper.nav.RoutePoint>>()
        for (f in m.queryRenderedFeatures(android.graphics.RectF(at.x - r, at.y - r, at.x + r, at.y + r), *ids)) {
            when (val g = f.geometry()) {
                is org.maplibre.geojson.LineString ->
                    out += g.coordinates().map { com.smsoft.carnavigationhelper.nav.RoutePoint(it.latitude(), it.longitude()) }
                is org.maplibre.geojson.MultiLineString ->
                    g.coordinates().forEach { line -> out += line.map { com.smsoft.carnavigationhelper.nav.RoutePoint(it.latitude(), it.longitude()) } }
                else -> {}
            }
        }
        return out
    }
    fun snapNow(m: MapLibreMap, lat: Double, lon: Double, bearing: Float?, speed: Float?, accuracy: Float?): com.smsoft.carnavigationhelper.nav.RoadSnap.Snapped? {
        if (!currentFreeDrive) return null
        // The arrow engine and the camera ask for the same fix: one (expensive, main thread) query of the rendered roads per fix
        val key = doubleArrayOf(lat, lon)
        (snapCache[0] as? DoubleArray)?.let { k ->
            if (k[0] == key[0] && k[1] == key[1]) return snapCache[1] as? com.smsoft.carnavigationhelper.nav.RoadSnap.Snapped
        }
        val r = try {
            com.smsoft.carnavigationhelper.nav.RoadSnap.snap(lat, lon, bearing, speed, accuracy, roadsNear(m, lat, lon))
        } catch (_: Exception) {
            null
        }
        snapCache[0] = key
        snapCache[1] = r
        return r
    }
    // The arrow: a position that was snapped keeps the car's own bearing blended with the road's (a bend of the drawn line
    // turns the arrow gently, not in one jump)
    fun blendBearing(road: Double, gps: Float?): Double {
        if (gps == null) return road
        val d = ((road - gps + 540.0) % 360.0) - 180.0
        return ((gps + d * 0.5) + 360.0) % 360.0
    }

    fun driveCamera(m: MapLibreMap, durationMs: Int, glide: Boolean = false) {
        val raw = (if (dr[7] > 0.5) RoutePoint(dr[4], dr[5]) else currentPosition) ?: return
        val snapped = if (dr[7] > 0.5) null else snapNow(m, raw.lat, raw.lon, currentBearing, currentSpeedMps, null)
        val p = snapped?.point ?: raw
        val padding = NavLayout.mapPadding(
            if (currentWide) LayoutMode.WIDE_LANDSCAPE else LayoutMode.PORTRAIT, mapView.width, mapView.height, true,
            bottomPx = mapBottomPx(),
        )
        // setPadding restarts the camera transform: only when it changed
        if (lastPadding[0] != padding) { m.setPadding(padding.left, padding.top, padding.right, padding.bottom); lastPadding[0] = padding }
        val rawBearing = if (snapped != null) blendBearing(snapped.bearingDeg, currentBearing)
        else if (dr[7] > 0.5) dr[6] else FollowCamera.bearing(currentBearing, currentSpeedMps, currentShape, currentProgress)
        // 21a: the camera turns with the smoothed bearing (low-pass + dead band), the arrow keeps the raw one: a map that
        // turned by a degree back and forth five times a second placed its labels again each time (they flashed)
        val bearing = cameraBearing.update(rawBearing, System.currentTimeMillis())
        // 18a: a zoom that hovers around a whole level is held on one side of it: every crossing swaps the tiles and lays out the
        // street names again (they go away and come back). Crossings are counted for the log (zoomLevels=)
        val lastZoom = cameraZoom[0].takeUnless { it.isNaN() }
        val zoom = AutoZoom.holdTileLevel(lastZoom, (autoZoomNow() + manualZoomOffset[0]).coerceIn(NavUiLogic.MAP_ZOOM_MIN, NavUiLogic.MAP_ZOOM_MAX))
        if (lastZoom != null && kotlin.math.floor(lastZoom) != kotlin.math.floor(zoom)) MapDiag.current()?.count(MapDiag.Counter.ZOOM_LEVELS)
        cameraZoom[0] = zoom
        // Predict where the car will be (speed, acceleration) and keep the arrow inside a safe box around the anchor
        val nowMs = System.currentTimeMillis()
        val v = (currentSpeedMps ?: 0f).toDouble()
        if (speedTrend[0].isNaN()) { speedTrend[0] = v; speedTrend[1] = nowMs.toDouble(); speedTrend[2] = 0.0 }
        else if (nowMs - speedTrend[1] >= 400) {
            speedTrend[2] = CameraLead.accel(speedTrend[2], speedTrend[0], v, (nowMs - speedTrend[1]) / 1000.0)
            speedTrend[0] = v; speedTrend[1] = nowMs.toDouble()
        }
        val d = context.resources.displayMetrics.density.coerceAtLeast(0.5f)
        val freeH = ((mapView.height - padding.top - padding.bottom) / d).toDouble().coerceAtLeast(60.0)
        val freeW = (mapView.width / d).toDouble().coerceAtLeast(60.0)
        val box = CameraLead.safeBox(freeH, freeW, 0.5, CameraLead.metersPerDp(zoom, p.lat))
        val cam = m.cameraPosition
        val camTarget = cam.target
        val brg = bearing ?: cam.bearing
        val plan = if (camTarget == null) CameraLead.Plan(p.lat, p.lon, durationMs)
        else CameraLead.plan(p.lat, p.lon, camTarget.latitude, camTarget.longitude, brg, v, speedTrend[2], durationMs, box)
        val builder = CameraPosition.Builder()
            .target(LatLng(plan.targetLat, plan.targetLon))
            .zoom(zoom)
            .tilt(NavUiLogic.TILT_DEGREES)
        if (bearing != null) builder.bearing(bearing)
        lastMoveMs[0] = nowMs
        // A normal follow move runs without easing for the whole interval, so the map glides from fix to fix
        MapDiag.current()?.count(MapDiag.Counter.CAMERA)
        // After a snap jump or a big lag the move is short and eased: the camera catches up, the arrow stays in view
        val catchUp = plan.durationMs < durationMs
        m.easeCamera(CameraUpdateFactory.newCameraPosition(builder.build()), plan.durationMs, !glide || catchUp)
        if (follow.state is FollowState.Returning) withFollow { cameraDriven() }
    }
    // + / - : while the camera follows the zoom changes the offset, else only the zoom of the map
    fun zoomStep(m: MapLibreMap, delta: Int) {
        if (currentNavigating && follow.drivesCamera) {
            manualZoomOffset[0] = NavUiLogic.manualOffsetAfterStep(
                m.cameraPosition.zoom, delta, appliedZoom[0].takeUnless { it.isNaN() } ?: NavUiLogic.zoomForSpeed(currentSpeedKmh),
            )
            withFollow { zoomButton() }
            driveCamera(m, 300)
        } else {
            MapDiag.current()?.count(MapDiag.Counter.CAMERA); m.animateCamera(CameraUpdateFactory.zoomTo(NavUiLogic.steppedZoom(m.cameraPosition.zoom, delta)), 300)
        }
    }

    // The whole route that is still ahead, north-up and flat. Following pauses like after a pan: it comes back by
    // itself after the usual delay, or at once with the recenter button
    fun showOverview(m: MapLibreMap) {
        val shape = currentShape ?: return
        val ahead = shape.ahead(currentProgress)
        if (ahead.size < 2 || !currentNavigating) return
        val bounds = org.maplibre.android.geometry.LatLngBounds.Builder()
            .includes(ahead.map { LatLng(it.lat, it.lon) })
            .build()
        withFollow { userGesture(System.currentTimeMillis()) }
        m.setPadding(0, 0, 0, 0)
        // The follow camera sets its padding again when it comes back (it compares with the last one it set)
        lastPadding[0] = null
        val w = mapView.width
        val h = mapView.height
        // Wide: right of the turn card and the ETA bar (they fill the left edge from top to bottom) and left of the
        // button column. Portrait: clear of the turn card at the top and of the bottom rows (speed, informer, ETA bar)
        val left = (w * (if (currentWide) OVERVIEW_LEFT_WIDE else 0.14f)).toInt()
        val right = (w * 0.14f).toInt()
        val top = (h * (if (currentWide) 0.12f else 0.36f)).toInt()
        val bottom = (h * (if (currentWide) 0.14f else 0.3f)).toInt()
        try {
            MapDiag.current()?.count(MapDiag.Counter.CAMERA); m.animateCamera(
                CameraUpdateFactory.newLatLngBounds(bounds, 0.0, 0.0, left, top, right, bottom),
                FollowCamera.EASE_MS,
            )
        } catch (_: Exception) {
            // A view that is too small for the padding: keep the camera
        }
    }
    fun recenterNow(m: MapLibreMap) {
        if (currentNavigating) {
            withFollow { recenterPressed() }
            driveCamera(m, FollowCamera.EASE_MS)
        }
    }
    if (controller != null) {
        androidx.compose.runtime.SideEffect {
            controller.followPaused = showRecenter
            controller.overview = { mapHolder[0]?.let { showOverview(it) } }
            controller.recenter = { mapHolder[0]?.let { recenterNow(it) } }
        }
    }

    fun hasLocationPermission() =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    // Shows the own position and follows it. Safe to call again: the component is only activated once.
    fun showOwnPosition(m: MapLibreMap, style: Style) {
        if (!hasLocationPermission()) return
        val lc = m.locationComponent
        if (!lc.isLocationComponentActivated) {
            lc.activateLocationComponent(
                LocationComponentActivationOptions.builder(context, style)
                    // The default engine, with the positions put on the road while driving without a trip (see snapNow)
                    .useDefaultLocationEngine(false)
                    .locationEngine(SnappingLocationEngine(context) { loc ->
                        val m = mapHolder[0]
                        // On a trip the arrow is the position of the navigation: put on the route line, or moved along it in a tunnel
                        val navPos = currentPosition
                        fun mode(s: String) { if (arrowMode[0] != s) { diag.event("arrow source ${arrowMode[0].ifEmpty { "-" }} -> $s"); arrowMode[0] = s } }
                        if (currentTrip && navPos != null) {
                            mode("nav-position")
                            if (dr[7] > 0.5) return@SnappingLocationEngine Location(loc).apply {
                                latitude = dr[4]; longitude = dr[5]; bearing = dr[6].toFloat()
                            }
                            return@SnappingLocationEngine Location(loc).apply {
                                latitude = navPos.lat
                                longitude = navPos.lon
                                currentBearing?.let { bearing = it }
                            }
                        }
                        val snapped = if (m == null || !currentFreeDrive) null else snapNow(
                            m, loc.latitude, loc.longitude,
                            if (loc.hasBearing()) loc.bearing else null,
                            if (loc.hasSpeed()) loc.speed else null,
                            if (loc.hasAccuracy()) loc.accuracy else null,
                        )
                        mode(if (snapped == null) "raw-gps" else "road-snap")
                        if (snapped == null) loc else Location(loc).apply {
                            latitude = snapped.point.lat
                            longitude = snapped.point.lon
                            bearing = blendBearing(snapped.bearingDeg, if (loc.hasBearing()) loc.bearing else null).toFloat()
                        }
                    })
                    // A bigger car arrow: it is found at a glance on the car screen
                    .locationComponentOptions(
                        org.maplibre.android.location.LocationComponentOptions.builder(context)
                            .minZoomIconScale(PUCK_SCALE_MIN)
                            .maxZoomIconScale(PUCK_SCALE_MAX)
                            .build()
                    )
                    .build()
            )
        }
        @Suppress("MissingPermission")
        lc.isLocationComponentEnabled = true
        if (currentNavigating) {
            // While navigating this app moves the camera (driveCamera): the component only shows the puck
            lc.cameraMode = CameraMode.NONE
            lc.renderMode = RenderMode.GPS
        } else {
            lc.cameraMode = CameraMode.TRACKING
            lc.renderMode = RenderMode.COMPASS
        }
    }

    // The route line lives in its own source and layer; they are added with the first route and after each style load
    fun applyRoute(style: Style, r: Route?) {
        val shape = currentShape
        routeDrawn[0] = currentProgress
        routeDrawn[1] = System.currentTimeMillis().toDouble()
        // 17a: two sources. Until now the whole rest of the route (half a megabyte of text for a long motorway route) was built
        // on the main thread and parsed and tiled again by the map every 2 seconds, all trip long
        val farJson: String
        val nearJson: String
        if (shape != null && r != null) {
            val u = routeSplit.reset(currentProgress, shape.totalMeters)
            farJson = RouteGeoJson.line(shape.ahead(u.farFrom ?: shape.totalMeters))
            nearJson = RouteGeoJson.line(shape.between(u.nearFrom, u.nearTo))
        } else {
            routeSplit.clear()
            farJson = RouteGeoJson.of(r)
            nearJson = RouteGeoJson.EMPTY
        }
        val source = style.getSourceAs<GeoJsonSource>(ROUTE_SOURCE)
        val nearSource = style.getSourceAs<GeoJsonSource>(ROUTE_NEAR_SOURCE)
        if (source != null && nearSource != null) {
            source.setGeoJson(farJson)
            nearSource.setGeoJson(nearJson)
        } else {
            diag.count(MapDiag.Counter.READDS)
            if (source != null) source.setGeoJson(farJson) else style.addSource(GeoJsonSource(ROUTE_SOURCE, farJson))
            if (nearSource != null) nearSource.setGeoJson(nearJson) else style.addSource(GeoJsonSource(ROUTE_NEAR_SOURCE, nearJson))
            // The route stays below the car arrow (the layers of the location component), else the wide line hides it
            val carLayer = style.layers.firstOrNull { it.id.contains("location") }?.id
            fun addRouteLayer(layer: LineLayer) {
                if (style.getLayer(layer.id) != null) return
                if (carLayer != null) style.addLayerBelow(layer, carLayer) else style.addLayer(layer)
            }
            fun casing(id: String, src: String) = LineLayer(id, src).withProperties(
                PropertyFactory.lineColor(if (dark) ROUTE_CASING_DARK else ROUTE_CASING_LIGHT),
                PropertyFactory.lineWidth(ROUTE_CASING_WIDTH),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
            )
            fun line(id: String, src: String) = LineLayer(id, src).withProperties(
                PropertyFactory.lineColor(ROUTE_COLOR),
                PropertyFactory.lineWidth(ROUTE_WIDTH),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
            )
            // Both casings (outlines) below, both lines above: where the two parts overlap nothing shows
            addRouteLayer(casing(ROUTE_CASING_LAYER, ROUTE_SOURCE))
            addRouteLayer(casing(ROUTE_NEAR_CASING_LAYER, ROUTE_NEAR_SOURCE))
            addRouteLayer(line(ROUTE_LAYER, ROUTE_SOURCE))
            addRouteLayer(line(ROUTE_NEAR_LAYER, ROUTE_NEAR_SOURCE))
        }
    }

    // The camera keeps the car in the free lower part of the map: padding for the left panel and the top
    fun applyPadding(m: MapLibreMap) {
        val mode = if (currentWide) LayoutMode.WIDE_LANDSCAPE else LayoutMode.PORTRAIT
        val p = NavLayout.mapPadding(mode, mapView.width, mapView.height, currentNavigating, mapBottomPx())
        m.setPadding(p.left, p.top, p.right, p.bottom)
        lastPadding[0] = null
    }

    // The first style load sets the camera, later loads (a region added, day to night) keep it
    var cameraSet = remember { booleanArrayOf(false) }
    // [0] the idle camera was put on the own position, [1] a finger moved the map: it is left alone then
    val idleCamera = remember { booleanArrayOf(false, false) }
    // Not navigating: the first fix (also a late one) takes the camera to the own position at a street level zoom, once
    LaunchedEffect(position, styleJson) {
        val p = position ?: return@LaunchedEffect
        if (followMode || idleCamera[0] || idleCamera[1]) return@LaunchedEffect
        mapView.getMapAsync { m ->
            m.getStyle {
                if (!idleCamera[0] && !idleCamera[1] && !currentNavigating) {
                    idleCamera[0] = true
                    lastPadding[0] = null
                    m.setPadding(0, 0, 0, 0)    // the own position in the middle of the screen (a padding left over from a trip would move it)
                    MapDiag.current()?.count(MapDiag.Counter.CAMERA); m.animateCamera(CameraUpdateFactory.newCameraPosition(CameraPosition.Builder().target(LatLng(p.lat, p.lon)).zoom(NavUiLogic.IDLE_ZOOM).bearing(0.0).tilt(0.0).build()), 800)
                }
            }
        }
    }
    LaunchedEffect(styleJson) {
        val prevStyleInputsWasNull = prevStyleInputs[0] == null
        val changed = diag.changedInputs(prevStyleInputs[0], styleInputs)
        prevStyleInputs[0] = styleInputs
        diag.count(MapDiag.Counter.STYLES)
        val styleStart = android.os.SystemClock.elapsedRealtime()
        diag.event("setStyle: ${if (prevStyleInputsWasNull) "new MapLayer" else if (changed.isEmpty()) "initial or json only" else "changed " + changed.joinToString(",")} (${styleJson.length} chars)")
        mapView.getMapAsync { m ->
            mapHolder[0] = m
            if (!longPressSet[0]) {
                longPressSet[0] = true
                m.addOnMapLongClickListener { ll ->
                    currentLongPress(RoutePoint(ll.latitude, ll.longitude))
                    true
                }
                // A tap on a road event marker opens its card. Any other tap on the map closes an open card
                m.addOnMapClickListener { ll ->
                    val id = eventMarkerAt(m, ll, context.resources.displayMetrics.density)
                    if (id != null) {
                        currentEventTap(id)
                        true
                    } else {
                        currentMapTap()
                        false
                    }
                }
                // A finger on the map (pan, pinch, rotate) pauses the follow camera; camera moves of the app do not
                m.addOnCameraMoveStartedListener { reason ->
                    if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) {
                        idleCamera[1] = true
                        withFollow { userGesture(System.currentTimeMillis()) }
                    }
                }
            }
            m.setStyle(Style.Builder().fromJson(styleJson)) { style ->
                styleLoaded = true
                diag.event("setStyle done in ${android.os.SystemClock.elapsedRealtime() - styleStart} ms")
                // Shield and POI images are generated, the style has no sprite (images are lost on every style load)
                MapIconRegistrar().register(style, dark)
                RoadEventMarkerIcons.register(style)
                if (!cameraSet[0]) {
                    cameraSet[0] = true
                    // Between Regensburg and Amberg until the own position is known
                    val here = currentPosition
                    if (here != null) {
                        m.setPadding(0, 0, 0, 0)
                        m.cameraPosition = CameraPosition.Builder().target(LatLng(here.lat, here.lon)).zoom(NavUiLogic.IDLE_ZOOM).build()
                        idleCamera[0] = true
                    } else m.cameraPosition = CameraPosition.Builder().target(LatLng(49.2, 11.98)).zoom(8.5).build()
                }
                showOwnPosition(m, style)
                applyRoute(style, currentRoute)
                applyEvents(style, currentEvents, currentProgress, currentShape, dark, currentMarkerScale, currentSelectedEvent)
                if (hasGlyphs) applyCallout(style, currentCalloutPoint, currentCalloutText, currentLabelScale)
            }
        }
    }
    // The callout of the next maneuver moves with every new maneuver
    LaunchedEffect(calloutPoint, calloutText, styleJson) {
        if (!hasGlyphs) return@LaunchedEffect
        mapView.getMapAsync { m -> m.getStyle { style -> applyCallout(style, calloutPoint, calloutText, labelScale) } }
    }

    // New route (or none): redraw the line. Navigation start: follow the position again
    LaunchedEffect(route, styleJson) {
        mapView.getMapAsync { m -> m.getStyle { style -> applyRoute(style, route) } }
    }
    // Markers and tinted stretches: redrawn when the events change, when a marker is passed (the set of markers changes)
    // and every 200 m (the stretches are cut at the car)
    val markerKey = remember(events, progressMeters, progressShape) {
        EventMarkers.select(events, progressMeters, progressShape).map { it.id to it.icon }
    }
    val stretchBucket = (progressMeters / STRETCH_REDRAW_METERS).toInt()
    LaunchedEffect(events, styleJson, markerKey, stretchBucket, eventMarkerScale, selectedEventId) {
        mapView.getMapAsync { m ->
            m.getStyle { style ->
                applyEvents(style, events, currentProgress, currentShape, dark, eventMarkerScale, selectedEventId)
            }
        }
    }
    LaunchedEffect(wide) {
        mapView.getMapAsync { m -> applyPadding(m) }
    }
    LaunchedEffect(followMode, styleJson) {
        mapView.getMapAsync { m ->
            m.getStyle {
                // The compass sits in the top right corner, where the navigation buttons are: off while navigating
                // (the map is heading-up then, the recenter button brings the car back)
                m.uiSettings.isCompassEnabled = !followMode
                currentControls?.let { c ->
                    val d = context.resources.displayMetrics.density
                    m.uiSettings.setCompassMargins(0, (c.compassTopDp * d).toInt(), (c.compassEndDp * d).toInt(), 0)
                    // The logo and the credit of the map stay readable beside an element in the bottom left corner
                    val start = (c.attributionStartDp * d).toInt()
                    val logoMargin = (LOGO_MARGIN_DP * d).toInt()
                    val bottom = (c.attributionBottomDp * d).toInt() + logoMargin
                    m.uiSettings.setLogoMargins(start + logoMargin, logoMargin, logoMargin, bottom)
                    m.uiSettings.setAttributionMargins(
                        start + (ATTRIBUTION_START_DP * d).toInt(), logoMargin, logoMargin, bottom,
                    )
                }
                if (followMode) {
                    applyPadding(m)
                    if (m.locationComponent.isLocationComponentActivated) {
                        m.locationComponent.cameraMode = CameraMode.NONE
                        m.locationComponent.renderMode = RenderMode.GPS
                    }
                    if (!follow.navigating) {
                        // Navigation start: the first move is an eased one to the car (the loop below)
                        manualZoomOffset[0] = 0.0
                        lastMoveMs[0] = -1L
                        zoomSpeed[0] = Double.NaN
                        zoomSpeed[1] = Double.NaN
                        fixTimes[0] = -1L
                        fixTimes[1] = -1L
                        withFollow { navigationStarted() }
                    }
                } else {
                    withFollow { navigationStopped() }
                    if (m.locationComponent.isLocationComponentActivated) {
                        // Back to the flat, north-up view
                        applyPadding(m)
                        m.locationComponent.tiltWhileTracking(0.0, 500L)
                        m.locationComponent.cameraMode = CameraMode.TRACKING
                        m.locationComponent.renderMode = RenderMode.COMPASS
                        MapDiag.current()?.count(MapDiag.Counter.CAMERA); m.animateCamera(CameraUpdateFactory.tiltTo(0.0))
                    }
                }
            }
        }
    }
    // The line behind the car is cut away, at most once per second
    LaunchedEffect(progressMeters) {
        val shape = currentShape ?: return@LaunchedEffect
        val last = routeDrawn[0].takeUnless { it.isNaN() }
        if (!NavUiLogic.routeRedrawDue(last, progressMeters, routeDrawn[1].toLong(), System.currentTimeMillis())) return@LaunchedEffect
        mapView.getMapAsync { m ->
            m.getStyle { style ->
                routeDrawn[0] = progressMeters
                routeDrawn[1] = System.currentTimeMillis().toDouble()
                val u = routeSplit.advance(progressMeters, shape.totalMeters)
                style.getSourceAs<GeoJsonSource>(ROUTE_NEAR_SOURCE)?.setGeoJson(RouteGeoJson.line(shape.between(u.nearFrom, u.nearTo)))
                u.farFrom?.let { from -> style.getSourceAs<GeoJsonSource>(ROUTE_SOURCE)?.setGeoJson(RouteGeoJson.line(shape.ahead(from))) }
            }
        }
    }
    // The follow camera glides from fix to fix: every new fix starts one camera move to it (position, bearing and zoom
    // together, without easing) that lasts as long as the fixes are apart, so it ends about when the next fix comes.
    // A new move replaces a running one from where the camera is, so moves never queue up or snap.
    LaunchedEffect(position, fixTimeMs, styleJson) {
        if (!followMode || position == null || !follow.drivesCamera || follow.state is FollowState.Returning) return@LaunchedEffect
        if (lastMoveMs[0] < 0) return@LaunchedEffect // the first move is the eased one of the timer below
        if (dr[7] > 0.5) return@LaunchedEffect // the dead reckoning tick moves the camera
        val now = fixTimeMs ?: System.currentTimeMillis()
        if (fixTimes[1] != now) {
            fixTimes[0] = fixTimes[1]
            fixTimes[1] = now
        }
        val duration = FollowCamera.moveDurationMs(fixTimes[0].takeIf { it >= 0 }, fixTimes[1])
        mapView.getMapAsync { m -> m.getStyle { driveCamera(m, duration, glide = true) } }
    }
    // The arrow on a trip: every position of the navigation (on the route line, also the dead-reckoned ones in a tunnel,
    // when the location provider sends nothing) is handed to the location component
    LaunchedEffect(position, fixTimeMs, bearingDeg, navigating, styleJson) {
        val p = position ?: return@LaunchedEffect
        if (!navigating || !hasLocationPermission()) return@LaunchedEffect
        if (dr[7] > 0.5) return@LaunchedEffect // the dead reckoning tick moves the arrow
        // 10y: jumps of the arrow between consecutive navigation positions
        val prev = lastArrowPos[0] as? RoutePoint
        val prevAt = lastArrowPos[1] as? Long
        val nowMs = System.currentTimeMillis()
        if (prev != null && prevAt != null) {
            val d = MapDiag.distanceM(prev.lat, prev.lon, p.lat, p.lon)
            if (d > MapDiag.ARROW_JUMP_M) {
                diag.count(MapDiag.Counter.ARROW_JUMPS)
                diag.event("arrow jump ${d.toInt()} m in ${nowMs - prevAt} ms (nav position, speed=${speedMps?.let { "%.1f".format(java.util.Locale.ROOT, it) }})")
            }
        }
        lastArrowPos[0] = p
        lastArrowPos[1] = nowMs
        mapView.getMapAsync { m ->
            val lc = m.locationComponent
            if (lc.isLocationComponentActivated && lc.isLocationComponentEnabled) {
                lc.forceLocationUpdate(Location("navigation").apply {
                    latitude = p.lat
                    longitude = p.lon
                    bearingDeg?.let { bearing = it }
                    speedMps?.let { speed = it }
                    accuracy = 5f
                    time = fixTimeMs ?: System.currentTimeMillis()
                })
            }
        }
    }
    // Dead reckoning: 5 times a second the arrow (and the camera with it) is moved along the route by speed and
    // acceleration from the last navigation position, so it glides between fixes, also while the position is stale
    // for seconds, and a late fix or a snap is eased in instead of jumping.
    LaunchedEffect(navigating, followMode, styleJson) {
        if (!navigating) { dr[7] = 0.0; return@LaunchedEffect }
        while (true) {
            val shape = currentShape
            val p = currentPosition
            val now = System.currentTimeMillis()
            // Off the route the progress stands still: the arrow would stay behind on the old route line (moving a little
            // forward and back with every fix) while the car drives away, until it was 60 m + 3 s of driving from it
            if (shape != null && p != null && !currentOffRoute && currentProgress.isFinite() && lastMoveMs[0] >= 0 && hasLocationPermission()) {
                val fm = currentFixMs
                val fixChanged = fm?.toDouble() != dr[8] || currentProgress != dr[9]
                if (fixChanged) {
                    dr[8] = fm?.toDouble() ?: Double.NaN; dr[9] = currentProgress
                    dr[0] = currentProgress
                    val age = if (fm == null) 0.0 else PositionPrediction.ageSeconds(fm, now)
                    dr[1] = now - age * 1000.0
                }
                val v = (currentSpeedMps ?: 0f).toDouble()
                val pred = ArrowDeadReckon.predictedProgress(dr[0], dr[1].toLong(), now, v, speedTrend[2], shape.totalMeters)
                val dt = if (dr[3] == 0.0) 0.2 else (now - dr[3]) / 1000.0
                dr[3] = now.toDouble()
                val shown = if (dr[2].isNaN()) pred else ArrowDeadReckon.follow(dr[2], pred, dt, v)
                val pt = shape.pointAt(shown)
                // Only while the position is really on the route line (not off route, not another road)
                if (pt != null && MapDiag.distanceM(pt.lat, pt.lon, p.lat, p.lon) < 60.0 + v * 3.0) {
                    dr[2] = shown; dr[4] = pt.lat; dr[5] = pt.lon
                    dr[6] = shape.bearingAt(shown, FollowCamera.LOOK_AHEAD_M) ?: (currentBearing?.toDouble() ?: dr[6])
                    dr[7] = 1.0
                    mapView.getMapAsync { m ->
                        val lc = m.locationComponent
                        if (lc.isLocationComponentActivated && lc.isLocationComponentEnabled) {
                            lc.forceLocationUpdate(Location("navigation").apply {
                                latitude = dr[4]; longitude = dr[5]; bearing = dr[6].toFloat()
                                speed = v.toFloat(); accuracy = 5f; time = now
                            })
                            if (follow.drivesCamera && follow.state !is FollowState.Returning) {
                                m.getStyle { driveCamera(m, 200, glide = true) }
                            }
                        }
                    }
                } else { dr[7] = 0.0; dr[2] = Double.NaN }
            } else { dr[7] = 0.0; dr[2] = Double.NaN }
            delay(200L)
        }
    }
    // The timer: every 250 ms the state machine is asked. It starts the first (eased) move after the start and the
    // return after a pause (by itself after 8 seconds), and it moves the camera when no fix did for a while (standing
    // car, late fix), so zoom and bearing still settle.
    LaunchedEffect(followMode, styleJson) {
        if (!followMode) return@LaunchedEffect
        while (true) {
            val now = System.currentTimeMillis()
            withFollow { tick(now) }
            val returning = follow.state is FollowState.Returning
            val first = lastMoveMs[0] < 0
            if (follow.drivesCamera && currentPosition != null &&
                (returning || first || (dr[7] < 0.5 && FollowCamera.lateMoveDue(lastMoveMs[0].takeIf { it >= 0 }, now)))
            ) {
                mapView.getMapAsync { m ->
                    m.getStyle {
                        if (first || returning) driveCamera(m, FollowCamera.EASE_MS)
                        else driveCamera(m, FollowCamera.FOLLOW_MOVE_MS, glide = true)
                    }
                }
            }
            delay(250L)
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, mapView) {
        // addObserver replays CREATE, START and RESUME up to the current state by itself; the tracker makes every
        // MapView call happen once, and nothing after the destroy that comes with each rotation
        val tracker = MapViewLifecycle()
        fun run(steps: List<MapViewLifecycle.Step>) {
            for (step in steps) when (step) {
                MapViewLifecycle.Step.CREATE -> mapView.onCreate(null)
                MapViewLifecycle.Step.START -> mapView.onStart()
                MapViewLifecycle.Step.RESUME -> {
                    mapView.onResume()
                    // The permission may have been granted while the app was away (first start)
                    mapHolder[0]?.getStyle { style -> mapHolder[0]?.let { showOwnPosition(it, style) } }
                }
                MapViewLifecycle.Step.PAUSE -> mapView.onPause()
                MapViewLifecycle.Step.STOP -> mapView.onStop()
                MapViewLifecycle.Step.DESTROY -> mapView.onDestroy()
            }
        }
        val observer = LifecycleEventObserver { _, event -> run(tracker.onEvent(event)) }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            run(tracker.dispose())
        }
    }

    Box(modifier) {
        AndroidView(factory = { mapView }, modifier = Modifier.matchParentSize())
        // The first start: the style and the first picture of the map take a moment, a loading screen covers the bare view until then
        if (!mapReady) {
            Box(Modifier.matchParentSize().background(MaterialTheme.colorScheme.surface)) {
                LoadingCircleWithText()
            }
        }
        // The buttons at the right edge share one column in a fixed order (recenter, zoom in, zoom out), so they never
        // overlap. They always show, on the idle map and while navigating, under the settings / player / minimise
        // buttons; NavLayout gives the place and how many of them fit ([MapControlsSpec]).
        if (controls != null) {
            val buttons = NavLayout.mapButtons(showRecenter = true, maxCount = controls.maxCount, navigating = navigating)
            val size = controls.buttonDp.dp
            Box(Modifier.absoluteOffset(controls.rect.left.dp, controls.rect.top.dp)) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(controls.gapDp.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    buttons.forEach { button ->
                        when (button) {
                            NavLayout.MapButton.RECENTER -> NavRoundButton(
                                icon = Icons.Default.MyLocation,
                                cd = stringResource(if (followMode) R.string.navui_recenter else R.string.map_my_location),
                                size = size,
                                tint = MaterialTheme.colorScheme.primary,
                                onClick = {
                                    val m = mapHolder[0] ?: return@NavRoundButton
                                    if (currentNavigating) {
                                        recenterNow(m)
                                        return@NavRoundButton
                                    }
                                    m.getStyle { style ->
                                        showOwnPosition(m, style)
                                        if (m.locationComponent.isLocationComponentActivated) {
                                            m.locationComponent.cameraMode = CameraMode.TRACKING
                                            m.locationComponent.zoomWhileTracking(14.0)
                                        }
                                    }
                                },
                            )
                            NavLayout.MapButton.ZOOM_IN -> NavRoundButton(
                                icon = Icons.Default.Add,
                                cd = stringResource(R.string.navui_zoom_in),
                                size = size,
                                onClick = {
                                    mapHolder[0]?.let { zoomStep(it, 1) }
                                },
                            )
                            NavLayout.MapButton.ZOOM_OUT -> NavRoundButton(
                                icon = Icons.Default.Remove,
                                cd = stringResource(R.string.navui_zoom_out),
                                size = size,
                                onClick = {
                                    mapHolder[0]?.let { zoomStep(it, -1) }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Where the zoom / recenter column sits and how big its buttons are (all in dp, from NavLayout). */
data class MapControlsSpec(
    val rect: com.smsoft.carnavigationhelper.nav.RectDp,
    val buttonDp: Float,
    val gapDp: Float,
    val maxCount: Int,
    /** Margins of the map's own compass (idle map, shown when the map is turned): left of the button column. */
    val compassTopDp: Float = 0f,
    val compassEndDp: Float = 0f,
    /**
     * Where the logo and the credit of the map sit, from the left and the bottom edge: beside the speed bubble and
     * above the bar while navigating.
     */
    val attributionStartDp: Float = 0f,
    val attributionBottomDp: Float = 0f,
    /** Height the bar at the bottom takes from the map (with its margin and the inset), 0 without a bar. */
    val mapBottomDp: Float = 0f,
)

/** The link between the navigation menu and the map camera: the map fills in the actions and the state. */
class MapController {
    /** True while the follow camera is paused (the user moved the map or looks at the overview). */
    var followPaused: Boolean by mutableStateOf(false)
    var overview: () -> Unit = {}
    var recenter: () -> Unit = {}
}

private const val MAP_MAX_FPS = 30
private const val ROUTE_SOURCE = "route-source"
private const val ROUTE_LAYER = "route-layer"
// The part of the route line at the car (see RouteLineSplit); ROUTE_SOURCE is the rest of the route
private const val ROUTE_NEAR_SOURCE = "route-near-source"
private const val ROUTE_NEAR_LAYER = "route-near-layer"
private const val ROUTE_NEAR_CASING_LAYER = "route-near-casing-layer"
// A wide, saturated line with a dark outline by day and a white one by night: it stands out from every road colour
private const val ROUTE_COLOR = "#2979FF"
private const val ROUTE_WIDTH = 10f
private const val ROUTE_CASING_WIDTH = 15f
// The default places of the MapLibre logo and of the "i" of the credit beside it
private const val LOGO_MARGIN_DP = 4f
private const val ATTRIBUTION_START_DP = 92f
// Share of the width that the route overview keeps free at the left on the wide screen: the turn card column
private const val OVERVIEW_LEFT_WIDE = NavLayout.TURN_CARD_MAX_FRACTION + 0.03f
private const val PUCK_SCALE_MIN = 1.3f
private const val PUCK_SCALE_MAX = 2.0f
private const val ROUTE_CASING_LAYER = "route-casing-layer"
private const val ROUTE_CASING_LIGHT = "#0B3D91"
private const val ROUTE_CASING_DARK = "#FFFFFF"

private const val CALLOUT_SOURCE = "maneuver-callout-source"
private const val CALLOUT_LAYER = "maneuver-callout-layer"
private const val CALLOUT_IMAGE = "maneuver-callout"
// Text size of the callout in dp at label scale 1 (the car screen uses 1.3)
private const val CALLOUT_TEXT_DP = 13f
private const val CALLOUT_COLOR = 0xFF1F8FC4.toInt()

/**
 * The bubble of the callout: a blue rounded rectangle with a small pointer at the bottom centre. It stretches around
 * the text (icon-text-fit) left and right of the pointer, so the pointer keeps its shape.
 */
private fun calloutBitmap(): android.graphics.Bitmap {
    // 4 pixels per dp
    val w = 192
    val body = 112
    val pointer = 30
    val bmp = android.graphics.Bitmap.createBitmap(w, body + pointer, android.graphics.Bitmap.Config.ARGB_8888)
    bmp.density = 640
    val c = android.graphics.Canvas(bmp)
    val fill = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = CALLOUT_COLOR }
    val edge = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = android.graphics.Paint.Style.STROKE
        strokeWidth = 6f
        strokeJoin = android.graphics.Paint.Join.ROUND
    }
    val tip = android.graphics.Path().apply {
        moveTo(w / 2f - 20f, body - 6f); lineTo(w / 2f, body + pointer - 4f); lineTo(w / 2f + 20f, body - 6f); close()
    }
    val rect = android.graphics.RectF(3f, 3f, w - 3f, body - 3f)
    c.drawPath(tip, edge)
    c.drawRoundRect(rect, 36f, 36f, edge)
    c.drawPath(tip, fill)
    c.drawRoundRect(rect, 36f, 36f, fill)
    return bmp
}

/**
 * The callout of the next maneuver (Waze style): a blue bubble with the name of the street to turn into, its pointer
 * at the maneuver point. A symbol, so it moves with the map. Without a point or a name the layer is empty.
 */
private fun applyCallout(style: Style, point: RoutePoint?, text: String?, labelScale: Float) {
    val json = if (point != null && !text.isNullOrBlank()) {
        val feature = org.maplibre.geojson.Feature.fromGeometry(org.maplibre.geojson.Point.fromLngLat(point.lon, point.lat))
        feature.addStringProperty("name", text)
        org.maplibre.geojson.FeatureCollection.fromFeature(feature)
    } else {
        org.maplibre.geojson.FeatureCollection.fromFeatures(emptyList())
    }
    val diag = MapDiag.current()
    val source = style.getSourceAs<GeoJsonSource>(CALLOUT_SOURCE)
    if (source != null) {
        if (text != lastCalloutText) {
            // the street name itself is not logged: length and a short hash tell the changes apart
            diag?.event("callout label ${if (text.isNullOrBlank()) "cleared" else "changed len=${text.length} h=${Integer.toHexString(text.hashCode())}"}")
            lastCalloutText = text
        }
        diag?.count(MapDiag.Counter.LABEL_UPDATES)
        source.setGeoJson(json)
        return
    }
    diag?.count(MapDiag.Counter.READDS)
    diag?.event("callout source+layer (re)added")
    if (style.getImage(CALLOUT_IMAGE) == null) {
        style.addImage(
            CALLOUT_IMAGE, calloutBitmap(),
            listOf(
                org.maplibre.android.maps.ImageStretches(40f, 72f),
                org.maplibre.android.maps.ImageStretches(120f, 152f),
            ),
            listOf(org.maplibre.android.maps.ImageStretches(40f, 72f)),
            org.maplibre.android.maps.ImageContent(36f, 18f, 156f, 94f),
        )
    }
    style.addSource(GeoJsonSource(CALLOUT_SOURCE, json))
    val layer = SymbolLayer(CALLOUT_LAYER, CALLOUT_SOURCE).withProperties(
        PropertyFactory.textField(Expression.get("name")),
        PropertyFactory.textFont(arrayOf(MapStyle.FONT)),
        PropertyFactory.textSize(CALLOUT_TEXT_DP * labelScale),
        PropertyFactory.textColor("#FFFFFF"),
        PropertyFactory.textMaxWidth(14f),
        // The bubble stands above the point, its pointer on it
        PropertyFactory.textAnchor(Property.TEXT_ANCHOR_BOTTOM),
        PropertyFactory.textOffset(arrayOf(0f, -0.95f)),
        PropertyFactory.iconImage(CALLOUT_IMAGE),
        PropertyFactory.iconTextFit(Property.ICON_TEXT_FIT_BOTH),
        PropertyFactory.iconAllowOverlap(true),
        PropertyFactory.iconIgnorePlacement(true),
        PropertyFactory.textAllowOverlap(true),
        PropertyFactory.textIgnorePlacement(true),
    )
    // Above the route, the labels and the event markers, below the car arrow
    val carLayer = style.layers.firstOrNull { it.id.contains("location") }?.id
    if (carLayer != null) style.addLayerBelow(layer, carLayer) else style.addLayer(layer)
}

private val eventApplyCache = EventApplyCache()

/**
 * What [applyEvents] last wrote into the style, to skip identical writes every 200 m. Keyed on the Style instance: a
 * style load gives a new instance (new, empty sources), so nothing is skipped after it.
 */
internal class EventApplyCache {
    private var owner: java.lang.ref.WeakReference<Any>? = null
    var stretch: String? = null
    var markers: String? = null

    fun bind(style: Any) {
        if (owner?.get() !== style) {
            owner = java.lang.ref.WeakReference(style)
            stretch = null
            markers = null
        }
    }

    fun sameStretch(json: String) = stretch == json
    fun sameMarkers(key: String) = markers == key
}

private var lastCalloutText: String? = null

private const val EVENT_SOURCE = "event-marker-source"
private const val EVENT_LAYER = "event-marker-layer"
private const val EVENT_STRETCH_SOURCE = "event-stretch-source"
private const val EVENT_STRETCH_LAYER = "event-stretch-layer"
private const val STRETCH_REDRAW_METERS = 200.0
// The selected marker (its card is open) is drawn this much bigger
private const val SELECTED_MARKER_FACTOR = 1.3f
// Symbols on the tilted map are drawn smaller with the distance (about 0.8 in the upper half of the screen, where the
// markers ahead are): this brings them back to their size in dp there
private const val PERSPECTIVE_COMPENSATION = 1.25f
// Half the size of the touch box around a tap that finds a marker, in dp
private const val MARKER_TOUCH_DP = 30f

/** The identifier of the road event marker under a tap at [ll], null when none was hit. */
private fun eventMarkerAt(m: MapLibreMap, ll: LatLng, density: Float): String? {
    if (m.style?.getLayer(EVENT_LAYER) == null) return null
    val p = m.projection.toScreenLocation(ll)
    val r = MARKER_TOUCH_DP * density
    val box = android.graphics.RectF(p.x - r, p.y - r, p.x + r, p.y + r)
    return try {
        m.queryRenderedFeatures(box, EVENT_LAYER).firstNotNullOfOrNull { f ->
            if (f.hasProperty("id")) f.getStringProperty("id") else null
        }
    } catch (_: Exception) {
        null
    }
}

/**
 * Road events on the map (Autobahn API), Waze-like: a pin per event ahead, by type, on the route line at the event's
 * start ([EventMarkers.select]), and the stretch of long events tinted on the route line. Symbols, so they move with
 * the map; the images are added after every style load ([RoadEventMarkerIcons.register]).
 */
private fun applyEvents(
    style: Style,
    events: List<RouteEvent>,
    progressMeters: Double,
    shape: RouteProgressShape?,
    dark: Boolean,
    markerScale: Float,
    selectedId: String?,
) {
    val scale = markerScale * PERSPECTIVE_COMPENSATION
    val markers = EventMarkers.select(events, progressMeters, shape)
    val markerJson = RoadEventGeoJson.markers(markers, dark)
    val stretchJson = RoadEventGeoJson.stretches(EventMarkers.stretches(events, progressMeters, shape))
    val size: Expression = if (selectedId != null) {
        Expression.switchCase(
            Expression.eq(Expression.get("id"), Expression.literal(selectedId)),
            Expression.literal(scale * SELECTED_MARKER_FACTOR),
            Expression.literal(scale),
        )
    } else {
        Expression.literal(scale)
    }
    // style.layers makes a Java peer for every layer: only when a layer is added
    fun carLayer(): String? = style.layers.firstOrNull { it.id.contains("location") }?.id
    val markerKey = markerJson + "|" + scale + "|" + selectedId
    eventApplyCache.bind(style)

    val stretchSource = style.getSourceAs<GeoJsonSource>(EVENT_STRETCH_SOURCE)
    if (stretchSource != null) {
        if (!eventApplyCache.sameStretch(stretchJson)) {
            stretchSource.setGeoJson(stretchJson)
            eventApplyCache.stretch = stretchJson
        }
    } else {
        eventApplyCache.stretch = stretchJson
        style.addSource(GeoJsonSource(EVENT_STRETCH_SOURCE, stretchJson))
        // On the route line (a narrower line in the colour of the event), below the car arrow and the markers
        val layer = LineLayer(EVENT_STRETCH_LAYER, EVENT_STRETCH_SOURCE).withProperties(
            PropertyFactory.lineColor(
                Expression.match(
                    Expression.get("kind"),
                    Expression.color(RoadEventMarkerIcons.fill(EventMarkerIcon.HAZARD, dark)),
                    Expression.stop(EventMarkerIcon.ROADWORKS.key, Expression.color(RoadEventMarkerIcons.fill(EventMarkerIcon.ROADWORKS, dark))),
                    Expression.stop(EventMarkerIcon.CLOSURE.key, Expression.color(RoadEventMarkerIcons.fill(EventMarkerIcon.CLOSURE, dark))),
                )
            ),
            PropertyFactory.lineWidth(ROUTE_WIDTH * 0.6f),
            PropertyFactory.lineOpacity(0.9f),
            PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
            PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
        )
        when {
            style.getLayer(ROUTE_NEAR_LAYER) != null -> style.addLayerAbove(layer, ROUTE_NEAR_LAYER)
            style.getLayer(ROUTE_LAYER) != null -> style.addLayerAbove(layer, ROUTE_LAYER)
            else -> carLayer().let { if (it != null) style.addLayerBelow(layer, it) else style.addLayer(layer) }
        }
    }

    val source = style.getSourceAs<GeoJsonSource>(EVENT_SOURCE)
    if (source != null) {
        if (eventApplyCache.sameMarkers(markerKey)) return
        MapDiag.current()?.count(MapDiag.Counter.LABEL_UPDATES)
        source.setGeoJson(markerJson)
        style.getLayer(EVENT_LAYER)?.setProperties(PropertyFactory.iconSize(size))
        eventApplyCache.markers = markerKey
        return
    }
    eventApplyCache.markers = markerKey
    MapDiag.current()?.count(MapDiag.Counter.READDS)
    style.addSource(GeoJsonSource(EVENT_SOURCE, markerJson))
    val layer = SymbolLayer(EVENT_LAYER, EVENT_SOURCE).withProperties(
        PropertyFactory.iconImage(Expression.get("icon")),
        PropertyFactory.iconSize(size),
        // The tip of the pin points at the road; upright on the tilted map
        PropertyFactory.iconAnchor(Property.ICON_ANCHOR_BOTTOM),
        PropertyFactory.iconPitchAlignment(Property.ICON_PITCH_ALIGNMENT_VIEWPORT),
        PropertyFactory.iconRotationAlignment(Property.ICON_ROTATION_ALIGNMENT_VIEWPORT),
        PropertyFactory.iconAllowOverlap(true),
        PropertyFactory.iconIgnorePlacement(true),
        PropertyFactory.symbolSortKey(Expression.get("sort")),
    )
    // Above the route and the map labels, below the car arrow
    carLayer().let { if (it != null) style.addLayerBelow(layer, it) else style.addLayer(layer) }
}

/** Style JSON of the map, the last few variants (day / night): generated once, not on every swap. */
internal object StyleCache {
    private val map = object : LinkedHashMap<List<Any>, String>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<List<Any>, String>?) = size > 4
    }

    fun get(paths: List<String>, dark: Boolean, hasGlyphs: Boolean, buildings3d: Boolean, labelScale: Float): String {
        val key = listOf<Any>(paths, dark, hasGlyphs, buildings3d, labelScale)
        synchronized(map) { map[key]?.let { return it } }
        val json = MapStyle.json(
            pmtilesPaths = paths, dark = dark, glyphsUrl = if (hasGlyphs) MapStyle.ASSET_GLYPHS else null,
            buildings3d = buildings3d, labelScale = labelScale,
        )
        synchronized(map) { map[key] = json }
        return json
    }
}
