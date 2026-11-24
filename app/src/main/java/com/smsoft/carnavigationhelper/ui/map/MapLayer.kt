package com.smsoft.carnavigationhelper.ui.map

import android.Manifest
import android.content.pm.PackageManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.foundation.layout.absoluteOffset
import com.smsoft.carnavigationhelper.ui.composable.NavRoundButton
import com.smsoft.carnavigationhelper.nav.AutoZoom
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
) {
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
    val currentNavigating by rememberUpdatedState(navigating)
    val currentWide by rememberUpdatedState(wide)
    val currentProgress by rememberUpdatedState(progressMeters)
    val progressShape = remember(route) { route?.let { RouteProgressShape(it.shape) } }
    val currentShape by rememberUpdatedState(progressShape)
    val currentPosition by rememberUpdatedState(position)
    val currentBearing by rememberUpdatedState(bearingDeg)
    val currentSpeedMps by rememberUpdatedState(speedMps)
    val currentSpeedKmh by rememberUpdatedState(speedKmh)
    val currentAutoZoom by rememberUpdatedState(autoZoom)
    val currentManeuverDistance by rememberUpdatedState(maneuverDistanceM)
    // The smoothed automatic zoom applied by the last camera move (NaN = none yet)
    val appliedZoom = remember { doubleArrayOf(Double.NaN) }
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
    val routeDrawn = remember { doubleArrayOf(Double.NaN, 0.0) }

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
        Box(modifier)
        return
    }
    val files = snapshot.first

    if (files.isEmpty()) {
        Box(
            modifier.background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.TopCenter
        ) {
            Text(
                text = stringResource(R.string.map_missing, snapshot.second),
                modifier = Modifier.statusBarsPadding().padding(24.dp),
                style = MaterialTheme.typography.bodySmall
            )
        }
        return
    }

    val dark = com.smsoft.carnavigationhelper.ui.theme.LocalNight.current
    val hasGlyphs = remember { context.assets.list("glyphs/${MapStyle.FONT}")?.isNotEmpty() == true }
    val styleJson = remember(files, dark, hasGlyphs, buildings3d, labelScale) {
        MapStyle.json(
            pmtilesPaths = files.map { it.absolutePath },
            dark = dark,
            glyphsUrl = if (hasGlyphs) MapStyle.ASSET_GLYPHS else null,
            buildings3d = buildings3d,
            labelScale = labelScale,
        )
    }

    val mapView = remember {
        MapLibre.getInstance(context)
        MapView(context)
    }
    val mapHolder = remember { arrayOfNulls<MapLibreMap>(1) }
    val longPressSet = remember { booleanArrayOf(false) }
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
        val dt = if (zoomSpeed[1].isNaN()) 0.0 else (now - zoomSpeed[1]) / 1000.0
        zoomSpeed[0] = AutoZoom.filteredKmh(zoomSpeed[0].takeUnless { it.isNaN() }, currentSpeedKmh, dt)
        zoomSpeed[1] = now.toDouble()
        val target = AutoZoom.target(zoomSpeed[0], currentManeuverDistance, currentAutoZoom, zoomView())
        val z = AutoZoom.smooth(appliedZoom[0].takeUnless { it.isNaN() }, target)
        appliedZoom[0] = z
        return z
    }
    fun driveCamera(m: MapLibreMap, durationMs: Int, glide: Boolean = false) {
        val p = currentPosition ?: return
        val padding = NavLayout.mapPadding(
            if (currentWide) LayoutMode.WIDE_LANDSCAPE else LayoutMode.PORTRAIT, mapView.width, mapView.height, true,
            bottomPx = mapBottomPx(),
        )
        m.setPadding(padding.left, padding.top, padding.right, padding.bottom)
        val bearing = FollowCamera.bearing(currentBearing, currentSpeedMps, currentShape, currentProgress)
        val builder = CameraPosition.Builder()
            .target(LatLng(p.lat, p.lon))
            .zoom((autoZoomNow() + manualZoomOffset[0]).coerceIn(NavUiLogic.MAP_ZOOM_MIN, NavUiLogic.MAP_ZOOM_MAX))
            .tilt(NavUiLogic.TILT_DEGREES)
        if (bearing != null) builder.bearing(bearing)
        lastMoveMs[0] = System.currentTimeMillis()
        // A normal follow move runs without easing for the whole interval, so the map glides from fix to fix
        m.easeCamera(CameraUpdateFactory.newCameraPosition(builder.build()), durationMs, !glide)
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
            m.animateCamera(CameraUpdateFactory.zoomTo(NavUiLogic.steppedZoom(m.cameraPosition.zoom, delta)), 300)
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
        val w = mapView.width
        val h = mapView.height
        // Wide: right of the turn card and the ETA bar (they fill the left edge from top to bottom) and left of the
        // button column. Portrait: clear of the turn card at the top and of the bottom rows (speed, informer, ETA bar)
        val left = (w * (if (currentWide) OVERVIEW_LEFT_WIDE else 0.14f)).toInt()
        val right = (w * 0.14f).toInt()
        val top = (h * (if (currentWide) 0.12f else 0.36f)).toInt()
        val bottom = (h * (if (currentWide) 0.14f else 0.3f)).toInt()
        try {
            m.animateCamera(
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
                    .useDefaultLocationEngine(true)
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
        val json = if (shape != null && r != null) RouteGeoJson.line(shape.ahead(currentProgress)) else RouteGeoJson.of(r)
        val source = style.getSourceAs<GeoJsonSource>(ROUTE_SOURCE)
        if (source != null) {
            source.setGeoJson(json)
        } else {
            style.addSource(GeoJsonSource(ROUTE_SOURCE, json))
            // The route stays below the car arrow (the layers of the location component), else the wide line hides it
            val carLayer = style.layers.firstOrNull { it.id.contains("location") }?.id
            fun addRouteLayer(layer: LineLayer) {
                if (carLayer != null) style.addLayerBelow(layer, carLayer) else style.addLayer(layer)
            }
            // The casing (outline) below, the line above
            addRouteLayer(
                LineLayer(ROUTE_CASING_LAYER, ROUTE_SOURCE).withProperties(
                    PropertyFactory.lineColor(if (dark) ROUTE_CASING_DARK else ROUTE_CASING_LIGHT),
                    PropertyFactory.lineWidth(ROUTE_CASING_WIDTH),
                    PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                    PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
                )
            )
            addRouteLayer(
                LineLayer(ROUTE_LAYER, ROUTE_SOURCE).withProperties(
                    PropertyFactory.lineColor(ROUTE_COLOR),
                    PropertyFactory.lineWidth(ROUTE_WIDTH),
                    PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                    PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
                )
            )
        }
    }

    // The camera keeps the car in the free lower part of the map: padding for the left panel and the top
    fun applyPadding(m: MapLibreMap) {
        val mode = if (currentWide) LayoutMode.WIDE_LANDSCAPE else LayoutMode.PORTRAIT
        val p = NavLayout.mapPadding(mode, mapView.width, mapView.height, currentNavigating, mapBottomPx())
        m.setPadding(p.left, p.top, p.right, p.bottom)
    }

    // The first style load sets the camera, later loads (a region added, day to night) keep it
    var cameraSet = remember { booleanArrayOf(false) }
    LaunchedEffect(styleJson) {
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
                        withFollow { userGesture(System.currentTimeMillis()) }
                    }
                }
            }
            m.setStyle(Style.Builder().fromJson(styleJson)) { style ->
                // Shield and POI images are generated, the style has no sprite (images are lost on every style load)
                MapIconRegistrar().register(style, dark)
                RoadEventMarkerIcons.register(style)
                if (!cameraSet[0]) {
                    cameraSet[0] = true
                    // Between Regensburg and Amberg until the own position is known
                    m.cameraPosition = CameraPosition.Builder().target(LatLng(49.2, 11.98)).zoom(8.5).build()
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
    LaunchedEffect(navigating, styleJson) {
        mapView.getMapAsync { m ->
            m.getStyle {
                // The compass sits in the top right corner, where the navigation buttons are: off while navigating
                // (the map is heading-up then, the recenter button brings the car back)
                m.uiSettings.isCompassEnabled = !navigating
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
                if (navigating) {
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
                        m.animateCamera(CameraUpdateFactory.tiltTo(0.0))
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
                style.getSourceAs<GeoJsonSource>(ROUTE_SOURCE)?.setGeoJson(RouteGeoJson.line(shape.ahead(progressMeters)))
            }
        }
    }
    // The follow camera glides from fix to fix: every new fix starts one camera move to it (position, bearing and zoom
    // together, without easing) that lasts as long as the fixes are apart, so it ends about when the next fix comes.
    // A new move replaces a running one from where the camera is, so moves never queue up or snap.
    LaunchedEffect(position, fixTimeMs, styleJson) {
        if (!navigating || position == null || !follow.drivesCamera || follow.state is FollowState.Returning) return@LaunchedEffect
        if (lastMoveMs[0] < 0) return@LaunchedEffect // the first move is the eased one of the timer below
        val now = fixTimeMs ?: System.currentTimeMillis()
        if (fixTimes[1] != now) {
            fixTimes[0] = fixTimes[1]
            fixTimes[1] = now
        }
        val duration = FollowCamera.moveDurationMs(fixTimes[0].takeIf { it >= 0 }, fixTimes[1])
        mapView.getMapAsync { m -> m.getStyle { driveCamera(m, duration, glide = true) } }
    }
    // The timer: every 250 ms the state machine is asked. It starts the first (eased) move after the start and the
    // return after a pause (by itself after 8 seconds), and it moves the camera when no fix did for a while (standing
    // car, late fix), so zoom and bearing still settle.
    LaunchedEffect(navigating, styleJson) {
        if (!navigating) return@LaunchedEffect
        while (true) {
            val now = System.currentTimeMillis()
            withFollow { tick(now) }
            val returning = follow.state is FollowState.Returning
            val first = lastMoveMs[0] < 0
            if (follow.drivesCamera && currentPosition != null &&
                (returning || first || FollowCamera.lateMoveDue(lastMoveMs[0].takeIf { it >= 0 }, now))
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
                                cd = stringResource(if (navigating) R.string.navui_recenter else R.string.map_my_location),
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

private const val ROUTE_SOURCE = "route-source"
private const val ROUTE_LAYER = "route-layer"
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
    val source = style.getSourceAs<GeoJsonSource>(CALLOUT_SOURCE)
    if (source != null) {
        source.setGeoJson(json)
        return
    }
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
    val carLayer = style.layers.firstOrNull { it.id.contains("location") }?.id

    val stretchSource = style.getSourceAs<GeoJsonSource>(EVENT_STRETCH_SOURCE)
    if (stretchSource != null) {
        stretchSource.setGeoJson(stretchJson)
    } else {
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
            style.getLayer(ROUTE_LAYER) != null -> style.addLayerAbove(layer, ROUTE_LAYER)
            carLayer != null -> style.addLayerBelow(layer, carLayer)
            else -> style.addLayer(layer)
        }
    }

    val source = style.getSourceAs<GeoJsonSource>(EVENT_SOURCE)
    if (source != null) {
        source.setGeoJson(markerJson)
        style.getLayer(EVENT_LAYER)?.setProperties(PropertyFactory.iconSize(size))
        return
    }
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
    if (carLayer != null) style.addLayerBelow(layer, carLayer) else style.addLayer(layer)
}
