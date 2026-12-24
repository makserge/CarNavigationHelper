package com.smsoft.carnavigationhelper.ui

import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.smsoft.carnavigationhelper.ui.composable.hideSystemBars
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import com.smsoft.carnavigationhelper.ui.map.MapLayer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.smsoft.carnavigationhelper.nav.NavigationState
import com.smsoft.carnavigationhelper.service.NavigationServiceRules
import com.smsoft.carnavigationhelper.ui.composable.NavigationBanner
import com.smsoft.carnavigationhelper.ui.composable.PlaceSearchButton
import com.smsoft.carnavigationhelper.ui.composable.PlaceSearchPanel
import com.smsoft.carnavigationhelper.ui.screen.main.PlaceSearchViewModel
import com.smsoft.carnavigationhelper.nav.ev.EvPhase
import com.smsoft.carnavigationhelper.nav.search.PlaceResult
import com.smsoft.carnavigationhelper.ui.ev.EvTripSheet
import com.smsoft.carnavigationhelper.ui.ev.EvTripViewModel
import com.smsoft.carnavigationhelper.ui.ev.PlaceActionPanel
import com.smsoft.carnavigationhelper.ui.screen.main.NavigationViewModel
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.github.only52607.compose.core.checkOverlayPermission
import com.smsoft.carnavigationhelper.service.ButtonService
import com.smsoft.carnavigationhelper.service.CollapseRules
import androidx.compose.ui.Modifier
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.smsoft.carnavigationhelper.data.Main
import com.smsoft.carnavigationhelper.data.Player
import com.smsoft.carnavigationhelper.data.Screen
import com.smsoft.carnavigationhelper.ui.screen.main.MainScreen
import com.smsoft.carnavigationhelper.ui.screen.main.NowPlayingViewModel
import com.smsoft.carnavigationhelper.nav.NowPlayingLogic
import com.smsoft.carnavigationhelper.ui.composable.NowPlayingInformer
import com.smsoft.carnavigationhelper.ui.composable.PlayerButton
import com.smsoft.carnavigationhelper.ui.composable.CollapseButton
import com.smsoft.carnavigationhelper.ui.composable.SettingsMapButton
import androidx.navigation.compose.currentBackStackEntryAsState
import com.smsoft.carnavigationhelper.ui.screen.player.PlayerScreen
import com.smsoft.carnavigationhelper.ui.screen.settings.SettingsScreen
import com.smsoft.carnavigationhelper.ui.theme.CarNavigationHelperTheme
import com.smsoft.carnavigationhelper.vehicle.ui.VehicleScreen
import dagger.hilt.android.AndroidEntryPoint

@Composable
fun AppNavigation() {
    val navController = rememberNavController()

    // The button is for the time the app UI is away (over another app), and hidden while the UI is in front.
    // It lives here, not in MainScreen: NavHost drops MainScreen on Player and Settings, and the button must
    // still show when the user leaves from those screens and hide when the task returns on them.
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                ButtonService.hideButton(context.applicationContext)
            }

            override fun onStop(owner: LifecycleOwner) {
                // Not for a closing activity: closing the app decides about the button itself (MainViewModel.closeApp)
                val finishing = (context as? android.app.Activity)?.isFinishing == true
                if (CollapseRules.showOnStop(checkOverlayPermission(context), finishing)) {
                    ButtonService.showButton(context.applicationContext)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // "Collapse to floating button": with the overlay permission the app goes to the background and the floating car
    // button (ButtonService, shown on stop) brings it back; without it the system overlay screen opens after a short
    // explanation, and the app collapses on the return if the permission was granted there.
    var showCollapsePermissionDialog by remember { mutableStateOf(false) }
    var pendingCollapse by remember { mutableStateOf(false) }
    val collapseNow: () -> Unit = {
        ButtonService.showButton(context.applicationContext)
        (context as? android.app.Activity)?.moveTaskToBack(true)
    }
    val onCollapse: () -> Unit = {
        when (CollapseRules.decide(checkOverlayPermission(context))) {
            CollapseRules.Decision.COLLAPSE -> collapseNow()
            CollapseRules.Decision.ASK_PERMISSION -> showCollapsePermissionDialog = true
        }
    }
    DisposableEffect(lifecycleOwner) {
        val observer = object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) {
                if (pendingCollapse) {
                    val granted = checkOverlayPermission(context)
                    pendingCollapse = false
                    if (CollapseRules.collapseAfterPermissionScreen(true, granted)) collapseNow()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    if (showCollapsePermissionDialog) {
        com.smsoft.carnavigationhelper.ui.composable.DialogPermission(
            androidx.compose.ui.res.stringResource(com.smsoft.carnavigationhelper.R.string.message_permission_to_collapse),
            onConfirm = {
                showCollapsePermissionDialog = false
                pendingCollapse = true
                try {
                    context.startActivity(
                        android.content.Intent(
                            android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            android.net.Uri.parse("package:" + context.packageName),
                        )
                    )
                } catch (_: Exception) {
                    pendingCollapse = false
                }
            },
            onDismiss = { showCollapsePermissionDialog = false },
        )
    }

    // The map sits behind all screens. Screens that should show it draw transparent: the start dialog (Main) and
    // the player while it only starts the music (Player(true)). All other screens cover it.
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
    val navViewModel: NavigationViewModel = hiltViewModel()
    val navState by navViewModel.state.collectAsStateWithLifecycle()
    val picking by navViewModel.picking.collectAsStateWithLifecycle()
    val roadEvents by navViewModel.roadEvents.collectAsStateWithLifecycle()
    val navigating = navState is NavigationState.Navigating
    val speedMps by navViewModel.speedMps.collectAsStateWithLifecycle()
    val fix by navViewModel.lastFix.collectAsStateWithLifecycle()
    // No trip running: the own position for the idle map (the camera centers on it at the start), only while the app is in front
    val idleFix by navViewModel.idleFix.collectAsStateWithLifecycle()
    val inFront by com.smsoft.carnavigationhelper.vehicle.AppForeground.state.collectAsStateWithLifecycle()
    val speedKmh = com.smsoft.carnavigationhelper.nav.NavUiLogic.speedKmh(speedMps)
    val showArrival by navViewModel.showArrival.collectAsStateWithLifecycle(initialValue = true)
    val muteSwitch by com.smsoft.carnavigationhelper.nav.VoiceMute.muted.collectAsStateWithLifecycle()
    val voiceVolume by navViewModel.voiceVolume.collectAsStateWithLifecycle(initialValue = 100)
    // A voice volume of 0 is silent too: the button shows it as muted
    val voiceMuted = com.smsoft.carnavigationhelper.nav.NavUiLogic.voiceMuted(muteSwitch, voiceVolume)
    // Setting "Interface size": it scales everything over the map and the labels of the map
    val interfacePercent by navViewModel.interfaceSize.collectAsStateWithLifecycle(
        initialValue = com.smsoft.carnavigationhelper.nav.NavLayout.INTERFACE_PERCENT_DEFAULT,
    )
    val interfaceScale = com.smsoft.carnavigationhelper.nav.NavLayout.interfaceScale(interfacePercent)
    val configuration = androidx.compose.ui.platform.LocalConfiguration.current
    val layoutMode = com.smsoft.carnavigationhelper.nav.NavLayout.layoutMode(
        configuration.screenWidthDp.toFloat(),
        configuration.screenHeightDp.toFloat(),
    )
    val wide = layoutMode == com.smsoft.carnavigationhelper.nav.LayoutMode.WIDE_LANDSCAPE
    val evPhaseNow by navViewModel.evPhase.collectAsStateWithLifecycle(initialValue = EvPhase.IDLE)
    val keepScreenOn by navViewModel.keepScreenOn.collectAsStateWithLifecycle(initialValue = false)
    KeepScreenOnEffect(keepScreenOn)
    val buildings3d by navViewModel.buildings3d.collectAsStateWithLifecycle(initialValue = true)
    val gpsLost by navViewModel.gpsLost.collectAsStateWithLifecycle()
    val limitNow by navViewModel.limitKmh.collectAsStateWithLifecycle()
    val showSpeedLimit by navViewModel.showSpeedLimit.collectAsStateWithLifecycle(initialValue = true)
    val limitKmh = if (showSpeedLimit) limitNow else null
    val autoZoom by navViewModel.autoZoom.collectAsStateWithLifecycle(initialValue = com.smsoft.carnavigationhelper.nav.AutoZoomConfig())
    var pendingLongPress by remember { mutableStateOf<com.smsoft.carnavigationhelper.nav.RoutePoint?>(null) }
    // The road event whose marker was tapped: its card shows over the map until a tap elsewhere or its time is up
    var selectedEventId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        navViewModel.tollNotices.collect { android.widget.Toast.makeText(context, com.smsoft.carnavigationhelper.R.string.nav_notice_toll, android.widget.Toast.LENGTH_LONG).show() }
    }
    LaunchedEffect(navigating) { if (!navigating) selectedEventId = null }
    LaunchedEffect(navigating, inFront) { navViewModel.setIdlePositionWanted(!navigating && inFront) }
    // No trip but the car is moving: the map follows it like in a trip (heading-up camera, speed zoom, the same arrow)
    val freeDriveDetector = remember { com.smsoft.carnavigationhelper.nav.FreeDriveDetector() }
    var freeDrive by remember { mutableStateOf(false) }
    LaunchedEffect(idleFix, navigating, inFront) {
        freeDrive = if (navigating || !inFront) {
            freeDriveDetector.reset()
            false
        } else {
            freeDriveDetector.update(idleFix?.speedMps, System.currentTimeMillis())
        }
    }
    // A standing car gets no new fix: the hold time is checked on a timer too
    LaunchedEffect(freeDrive, navigating, inFront) {
        while (freeDrive && !navigating && inFront) {
            kotlinx.coroutines.delay(5_000L)
            freeDrive = freeDriveDetector.update(idleFix?.speedMps, System.currentTimeMillis())
        }
    }
    // The whole overlay is sized and placed from the real window: its size in dp, the font scale and the safe insets
    val density = androidx.compose.ui.platform.LocalDensity.current
    val layoutDirection = androidx.compose.ui.platform.LocalLayoutDirection.current
    val safeInsets = androidx.compose.foundation.layout.WindowInsets.safeDrawing
    val screen = with(density) {
        com.smsoft.carnavigationhelper.nav.ScreenDp(
            widthDp = maxWidth.value,
            heightDp = maxHeight.value,
            fontScale = fontScale,
            insetLeftDp = safeInsets.getLeft(this, layoutDirection).toDp().value,
            insetTopDp = safeInsets.getTop(this).toDp().value,
            insetRightDp = safeInsets.getRight(this, layoutDirection).toDp().value,
            insetBottomDp = safeInsets.getBottom(this).toDp().value,
            interfaceScale = interfaceScale,
        )
    }
    val metrics = com.smsoft.carnavigationhelper.nav.NavLayout.metrics(layoutMode, screen)
    val idleBannerAtTop = NowPlayingLogic.idleButtonsPlace(wide, navState is NavigationState.Idle, picking) ==
        NowPlayingLogic.IdleButtonsPlace.BOTTOM_COLUMN
    val mapController = remember { com.smsoft.carnavigationhelper.ui.map.MapController() }
    // Recenter / zoom column of the map: under the three buttons at the right edge, idle and navigating alike (on the
    // wide screen the same six places; in portrait it ends above the ETA bar while navigating, so fewer may fit)
    val mapControls = if (navigating) {
        com.smsoft.carnavigationhelper.nav.NavLayout.navSlots(layoutMode, screen, com.smsoft.carnavigationhelper.nav.NavWants(), metrics)
            .let { com.smsoft.carnavigationhelper.ui.map.MapControlsSpec(
                it.mapControls, it.buttonDp, it.columnGapDp, it.mapControlCount,
                compassTopDp = screen.insetTopDp + metrics.edgeDp,
                compassEndDp = screen.insetRightDp + metrics.edgeDp + it.buttonDp + metrics.gapDp,
                // The bar fills the bottom: the map credit moves above it, beside the speed bubble, and the car
                // sits in the middle of the map above the bar
                attributionStartDp = if (wide) it.speed.right + metrics.gapDp else 0f,
                attributionBottomDp = if (wide) screen.heightDp - it.eta.top else 0f,
                mapBottomDp = if (wide) screen.heightDp - it.eta.top else 0f,
            ) }
    } else {
        com.smsoft.carnavigationhelper.nav.NavLayout.idleSlots(
            layoutMode, screen, com.smsoft.carnavigationhelper.nav.IdleWants(bannerAtTop = idleBannerAtTop), metrics,
        ).let { com.smsoft.carnavigationhelper.ui.map.MapControlsSpec(
                it.mapControls, it.buttonDp, it.columnGapDp, it.mapControlCount,
                compassTopDp = screen.insetTopDp + metrics.edgeDp,
                compassEndDp = screen.insetRightDp + metrics.edgeDp + it.buttonDp + metrics.gapDp,
            ) }
    }
    // The callout of the next maneuver on the map: its point and the street to turn into (not while off the route)
    val callout = (navState as? NavigationState.Navigating)?.takeIf { !it.nav.offRoute }?.let { n ->
        val m = n.maneuver ?: return@let null
        val name = m.streetNames.firstOrNull { it.isNotBlank() } ?: m.towardNames.firstOrNull { it.isNotBlank() }
        val point = n.route.shape.getOrNull(m.beginShapeIndex)
        if (name != null && point != null) point to name else null
    }
    var mapsMissing by remember { mutableStateOf(false) }
    MapLayer(
        Modifier.fillMaxSize(),
        onMapsMissing = { mapsMissing = it },
        route = (navState as? NavigationState.Navigating)?.route,
        navigating = navigating,
        progressMeters = (navState as? NavigationState.Navigating)?.nav?.progressMeters ?: 0.0,
        speedKmh = com.smsoft.carnavigationhelper.nav.NavUiLogic.speedKmh(speedMps ?: idleFix?.speedMps),
        position = (fix ?: idleFix)?.point,
        bearingDeg = (fix ?: idleFix)?.bearingDeg,
        speedMps = speedMps ?: idleFix?.speedMps,
        freeDrive = freeDrive,
        offRoute = (navState as? NavigationState.Navigating)?.nav?.offRoute == true,
        wide = wide,
        buildings3d = buildings3d,
        labelScale = com.smsoft.carnavigationhelper.nav.NavLayout.mapLabelScale(layoutMode, interfaceScale),
        autoZoom = autoZoom,
        maneuverDistanceM = (navState as? NavigationState.Navigating)?.nav?.distanceToManeuverMeters,
        events = if (navigating) roadEvents else emptyList(),
        controls = mapControls,
        controller = mapController,
        eventMarkerScale = com.smsoft.carnavigationhelper.nav.NavLayout.eventMarkerDp(metrics) / com.smsoft.carnavigationhelper.ui.map.RoadEventMarkerIcons.BASE_DP,
        selectedEventId = selectedEventId,
        fixTimeMs = (fix ?: idleFix)?.timeMs,
        calloutPoint = callout?.first,
        calloutText = callout?.second,
        onEventTap = { selectedEventId = it },
        onMapTap = { selectedEventId = null },
        onLongPress = {
            // A running route (or EV leg) is not replaced by a slip of the finger: ask first
            if (NavigationServiceRules.routeNeedsConfirmToReplace(navState, evPhaseNow)) pendingLongPress = it
            else navViewModel.startTo(it)
        },
    )
    val confirmPoint = pendingLongPress
    if (confirmPoint != null) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { pendingLongPress = null },
            title = { com.smsoft.carnavigationhelper.ui.composable.HideSystemBarsInDialog(); androidx.compose.material3.Text(androidx.compose.ui.res.stringResource(com.smsoft.carnavigationhelper.R.string.long_press_replace_title)) },
            text = { androidx.compose.material3.Text(androidx.compose.ui.res.stringResource(com.smsoft.carnavigationhelper.R.string.long_press_replace_text)) },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    pendingLongPress = null
                    navViewModel.startTo(confirmPoint)
                }) { androidx.compose.material3.Text(androidx.compose.ui.res.stringResource(com.smsoft.carnavigationhelper.R.string.long_press_replace_confirm)) }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { pendingLongPress = null }) {
                    androidx.compose.material3.Text(androidx.compose.ui.res.stringResource(com.smsoft.carnavigationhelper.R.string.long_press_replace_cancel))
                }
            },
        )
    }
    // The map is in front only on the Main entry; Player, Settings and Vehicle cover it
    val backStackEntry by navController.currentBackStackEntryAsState()
    val mapInFront = backStackEntry?.destination?.hasRoute<Main>() == true
    // Settings, Player or any other screen in front: the start countdown is over for good
    androidx.compose.runtime.LaunchedEffect(mapInFront, backStackEntry) {
        // The hidden Player(true) of the launch (it starts the music behind the map) is no screen the user opened
        val launchPlayer = backStackEntry?.destination?.hasRoute<Player>() == true &&
            backStackEntry?.toRoute<Player>()?.isForceNavigation == true
        // Only a screen the user opened ends the countdown (not the launch's Main -> Player -> Main hand-over)
        val route = backStackEntry?.destination?.route
        val userScreen = route == Screen.Settings.route || route == Screen.Vehicle.route ||
            (backStackEntry?.destination?.hasRoute<Player>() == true && !launchPlayer)
        if (backStackEntry != null && !mapInFront && userScreen) {
            com.smsoft.carnavigationhelper.ui.screen.main.StartCountdownState.send(com.smsoft.carnavigationhelper.ui.screen.main.StartCountdown.Event.ScreenOpened)
        }
    }
    // The start dialog (MainScreen) shows on the Main(forced) entry while idle and not picking, and only while the
    // automatic start is under way (MainScreen reports that)
    var startDialogOnScreen by remember { mutableStateOf(false) }
    val startDialogShown = startDialogOnScreen && NowPlayingLogic.startDialogUp(
        mapInFront, navState is NavigationState.Idle, picking,
        backStackEntry?.takeIf { mapInFront }?.toRoute<Main>()?.isForceNavigation == true,
    )
    val searchViewModel: PlaceSearchViewModel = hiltViewModel()
    val searchState by searchViewModel.state.collectAsStateWithLifecycle()
    val searchOnlineEnabled by searchViewModel.onlineEnabled.collectAsStateWithLifecycle()
    val searchHistory by searchViewModel.history.collectAsStateWithLifecycle()
    var searchOpen by remember { mutableStateOf(false) }
    val idle = navState is NavigationState.Idle
    LaunchedEffect(picking) {
        if (picking) {
            searchViewModel.refresh()
            searchOpen = true
        }
    }
    LaunchedEffect(idle) { if (!idle) searchOpen = false }
    val showSearch = idle
    val evViewModel: EvTripViewModel = hiltViewModel()
    val evState by evViewModel.state.collectAsStateWithLifecycle()
    val evAvailable by evViewModel.available.collectAsStateWithLifecycle()
    var pendingPlace by remember { mutableStateOf<PlaceResult?>(null) }
    val evPlanning = evState.phase == EvPhase.PLANNING || evState.phase == EvPhase.NEEDS_SOC || evState.phase == EvPhase.PREVIEW
    val place = pendingPlace
    // The panels and banners over the map get text sizes that read from the driver's seat
    com.smsoft.carnavigationhelper.ui.composable.NavTextScale(wide, metrics.scale) {
    if (showSearch && searchOpen && place != null) {
        PlaceActionPanel(
            title = place.title,
            subtitle = place.subtitle,
            evAvailable = evAvailable,
            onGo = { pendingPlace = null; searchViewModel.choose(place) },
            onEvTrip = {
                pendingPlace = null
                searchOpen = false
                searchViewModel.rememberDestination(place)
                searchViewModel.clear()
                evViewModel.prepare(place.point, place.title)
            },
            onCancel = { pendingPlace = null },
            modifier = Modifier.align(Alignment.TopCenter).widthIn(max = 640.dp),
        )
    } else if (showSearch && searchOpen && !evPlanning) {
        PlaceSearchPanel(
            state = searchState,
            onQuery = searchViewModel::setQuery,
            // With EV trips available the choice of Go or EV trip comes first
            onChoose = { r -> if (evAvailable) pendingPlace = r else searchViewModel.choose(r) },
            onClose = { searchOpen = false; searchViewModel.clear() },
            modifier = Modifier.align(Alignment.TopCenter).widthIn(max = 640.dp),
            history = searchHistory,
            // A recent destination goes the same way as a search result (Go or EV trip)
            onChooseHistory = { entry ->
                if (evAvailable) pendingPlace = entry.toPlaceResult() else searchViewModel.chooseHistory(entry)
            },
            onDeleteHistory = searchViewModel::deleteHistory,
            onClearHistory = searchViewModel::clearHistory,
            onlineEnabled = searchOnlineEnabled,
            onTurnOnOnline = searchViewModel::turnOnOnlineSearch,
        )
    } else if (evPlanning) {
        EvTripSheet(
            state = evState,
            onMode = evViewModel::setMode,
            onSoc = evViewModel::setSoc,
            onUseLastKnown = evViewModel::useLastKnownSoc,
            onStart = evViewModel::start,
            onCancel = evViewModel::cancel,
            modifier = Modifier.align(Alignment.TopCenter).widthIn(max = 640.dp),
        )
    } else {
        // Without a running navigation: the hint, "calculating", arrival or error banner at the top centre. While
        // navigating the turn card and everything else come from NavigationOverlay below.
        NavigationBanner(
            navState, picking, navViewModel::stop,
            Modifier.align(Alignment.TopCenter),
            wide = wide,
            ev = evState.takeIf { it.phase != EvPhase.IDLE },
            onEvContinue = evViewModel::continueTrip,
            noGps = gpsLost,
            maxWidthDp = com.smsoft.carnavigationhelper.nav.NavLayout.bannerMaxWidthDp(layoutMode, screen, metrics),
        )
        if (showSearch && !picking && !startDialogShown) {
            // The closed search: a compact field at the top left (not under the start dialog, where it would be dead)
            val searchSlot = com.smsoft.carnavigationhelper.nav.NavLayout.idleSlots(
                layoutMode, screen, com.smsoft.carnavigationhelper.nav.IdleWants(), metrics,
            ).search
            com.smsoft.carnavigationhelper.ui.composable.Slot(searchSlot) {
                PlaceSearchButton(
                    onClick = { searchViewModel.refresh(); searchOpen = true },
                    textDp = metrics.pillTextDp + 2f * metrics.scale,
                    scale = metrics.scale,
                )
            }
        }
    }
    }
    val nowPlayingVm: NowPlayingViewModel = hiltViewModel()
    val nowPlayingOn by nowPlayingVm.enabled.collectAsStateWithLifecycle(initialValue = true)
    val nowPlayingUi by nowPlayingVm.state.collectAsStateWithLifecycle()
    val showNowPlaying = NowPlayingLogic.visible(nowPlayingOn, nowPlayingUi.loaded, mapInFront)
    val openPlayer: () -> Unit = {
        if (navController.currentDestination?.hasRoute<Main>() == true) navController.navigate(Player(isForceNavigation = false))
    }
    (navState as? NavigationState.Navigating)?.let { navigatingState ->
        com.smsoft.carnavigationhelper.ui.composable.NavigationOverlay(
            state = navigatingState,
            mode = layoutMode,
            screen = screen,
            speedKmh = speedKmh,
            limitKmh = limitKmh,
            gpsLost = gpsLost,
            showArrival = showArrival,
            onToggleArrival = { navViewModel.setShowArrival(!showArrival) },
            onStop = navViewModel::stop,
            // The settings screen opens over the map, Back returns to the running navigation
            onSettings = { navController.navigate(Screen.Settings.route) { launchSingleTop = true } },
            events = roadEvents,
            muted = voiceMuted,
            onToggleMute = { com.smsoft.carnavigationhelper.nav.VoiceMute.toggle() },
            onMarkQuiet = { com.smsoft.carnavigationhelper.diag.AnnounceDiagLog.get(context).markQuiet() },
            onPlayer = openPlayer,
            onCollapse = onCollapse,
            nowPlaying = nowPlayingUi.takeIf { showNowPlaying },
            ev = evState.takeIf { it.phase != EvPhase.IDLE },
            onEvContinue = evViewModel::continueTrip,
            followPaused = mapController.followPaused,
            onOverview = { mapController.overview() },
            onRecenter = { mapController.recenter() },
            // An open EV sheet covers the top: no turn card under it
            showTurnColumn = !evPlanning,
            selectedEventId = selectedEventId,
            onCloseEvent = { selectedEventId = null },
        )
    }
    NavHost(navController = navController, startDestination = Main()) {
        composable<Main> { backStackEntry ->
            val args = backStackEntry.toRoute<Main>()
            MainScreen(
                wide = wide,
                startDialogMaxWidthDp = com.smsoft.carnavigationhelper.nav.NavLayout.startDialogMaxWidthDp(layoutMode, screen, metrics),
                scale = metrics.scale,
                isForceNavigation = args.isForceNavigation,
                onStartDialogShown = { startDialogOnScreen = it },
                onPlayAction = {
                    // Main(false) only starts the player, it must not stay in the back stack
                    navController.navigate(Player(isForceNavigation = true)) {
                        popUpTo<Main> { inclusive = true }
                    }
                },
            )
        }

        composable<Player> { backStackEntry ->
            val args = backStackEntry.toRoute<Player>()
            // Player(true) is the only back stack entry until the music starts, then Main(true)
            // replaces it. A second call (Back plus playback start) must not add another Main.
            val openForcedMain: () -> Unit = {
                if (navController.currentDestination?.hasRoute<Main>() != true) {
                    navController.navigate(Main(isForceNavigation = true)) {
                        popUpTo<Player> { inclusive = true }
                    }
                }
            }
            val onBack: () -> Unit = {
                if (args.isForceNavigation) openForcedMain() else navController.navigateUp()
            }
            // There is no Main below Player(true) to go back to
            BackHandler(enabled = args.isForceNavigation, onBack = onBack)
            PlayerScreen(
                // Player(true) starts the music for the trip behind the map, the map stays visible
                hidden = args.isForceNavigation,
                onBack = onBack,
                onPlay = {
                    if (args.isForceNavigation) {
                        openForcedMain()
                    }
                },
            )
        }

        // One settings screen with tabs. It covers the map but does not touch the navigation: a running route goes
        // on (the service and the map layer below stay), Back returns to it
        composable(Screen.Settings.route) {
            SettingsScreen(
                onVehicleAction = {
                    navController.navigate(Screen.Vehicle.route)
                },
            ) {
                navController.navigateUp()
            }
        }

        composable(Screen.Vehicle.route) {
            VehicleScreen {
                navController.navigateUp()
            }
        }

    }

    // Without a running navigation (idle map, search, route preview): a column of three compact round buttons (settings,
    // player, minimise) at the top right and the informer pill at the bottom left, placed by NavLayout.idleSlots (while
    // navigating NavigationOverlay draws the same three buttons at the same place, see NavLayout.navSlots). They
    // are composed AFTER the NavHost, so they are drawn above the start dialog (an in-tree panel with a scrim, see
    // MainScreen) and stay tappable while it shows; the dialog is never wider than the room between the columns. Under
    // an open search / place / EV panel the informer (and in portrait the buttons) give way.
    val panelOpen = (showSearch && searchOpen) || evPlanning
    val overlay = NowPlayingLogic.idleOverlay(navigating, mapInFront, wide, panelOpen)
    // True only in the composition right after a trip ended (the informer then shrinks from the trip width)
    val wasNavigating = remember { booleanArrayOf(false) }
    val tripJustEnded = wasNavigating[0] && !navigating
    androidx.compose.runtime.SideEffect { wasNavigating[0] = navigating }
    if (overlay.buttons || overlay.informer) {
        val idleSlots = com.smsoft.carnavigationhelper.nav.NavLayout.idleSlots(
            layoutMode, screen,
            com.smsoft.carnavigationhelper.nav.IdleWants(
                informer = overlay.informer && showNowPlaying,
                startDialog = startDialogShown,
                bannerAtTop = idleBannerAtTop,
            ),
            metrics,
        )
        if (overlay.buttons) {
            val playerCd = androidx.compose.ui.res.stringResource(com.smsoft.carnavigationhelper.R.string.player)
            val openSettings: () -> Unit = { navController.navigate(Screen.Settings.route) { launchSingleTop = true } }
            val buttonSize = idleSlots.buttonDp.dp
            com.smsoft.carnavigationhelper.ui.composable.Slot(idleSlots.buttons) {
                androidx.compose.foundation.layout.Column(
                    verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(idleSlots.columnGapDp.dp),
                ) {
                    SettingsMapButton(openSettings, buttonSize)
                    PlayerButton(playerCd, openPlayer, buttonSize)
                    CollapseButton(onCollapse, buttonSize)
                }
            }
        }
        idleSlots.informer?.let { rect ->
            // The touch area is at least 48 dp high, the pill inside keeps its height
            val grow = ((com.smsoft.carnavigationhelper.nav.NavLayout.MAP_MIN_TOUCH_DP - rect.height) / 2f).coerceAtLeast(0f)
            // After a trip the pill shrinks from the trip width to its idle width (never wider than the room)
            val tripWidth = if (tripJustEnded) com.smsoft.carnavigationhelper.nav.NavLayout.navSlots(
                layoutMode, screen, com.smsoft.carnavigationhelper.nav.NavWants(informer = true), metrics,
            ).informer?.width else null
            val room = idleSlots.mapControls.left - metrics.gapDp - rect.left
            val w = com.smsoft.carnavigationhelper.ui.composable.rememberAnimatedSongWidth(rect.width, tripWidth?.let { minOf(it, room) })
            com.smsoft.carnavigationhelper.ui.composable.Slot(
                com.smsoft.carnavigationhelper.nav.RectDp(rect.left, rect.top - grow, rect.left + w, rect.bottom + grow),
                contentAlignment = Alignment.Center,
            ) { NowPlayingInformer(nowPlayingUi, metrics, openPlayer, alignment = Alignment.CenterStart) }
        }
    }
    // A stick with an update pack was plugged in: a card on the idle map, never a dialog, never an import by itself.
    // It waits while the start dialog or a search / trip panel is up. Wide screen: at the top between the search field
    // and the button column, so the position marker stays free; portrait: at the bottom, above the song banner
    if (mapInFront && !navigating && !startDialogShown && !panelOpen) {
        val openUsbImport: () -> Unit = {
            com.smsoft.carnavigationhelper.ui.screen.settings.SettingsLaunch.pending =
                com.smsoft.carnavigationhelper.ui.screen.settings.SettingsDetail.USB_IMPORT
            navController.navigate(Screen.Settings.route) { launchSingleTop = true }
        }
        val usbSlots = com.smsoft.carnavigationhelper.nav.NavLayout.idleSlots(
            layoutMode, screen,
            com.smsoft.carnavigationhelper.nav.IdleWants(informer = overlay.informer && showNowPlaying, bannerAtTop = idleBannerAtTop),
            metrics,
        )
        val usbRect = if (wide) {
            com.smsoft.carnavigationhelper.nav.RectDp(
                usbSlots.search.right + metrics.gapDp, usbSlots.search.top,
                usbSlots.buttons.left - metrics.gapDp, screen.heightDp - screen.insetBottomDp - metrics.edgeDp,
            )
        } else {
            val bottom = (usbSlots.informer?.top ?: (screen.heightDp - screen.insetBottomDp)) - metrics.gapDp
            com.smsoft.carnavigationhelper.nav.RectDp(
                screen.insetLeftDp + metrics.edgeDp, usbSlots.search.bottom + metrics.gapDp,
                usbSlots.mapControls.left - metrics.gapDp, bottom,
            )
        }
        if (usbRect.width > 0f && usbRect.height > 0f) {
            com.smsoft.carnavigationhelper.ui.composable.Slot(
                usbRect,
                contentAlignment = if (wide) Alignment.TopCenter else Alignment.BottomCenter,
            ) {
                com.smsoft.carnavigationhelper.ui.composable.NavTextScale(wide, metrics.scale) {
                    com.smsoft.carnavigationhelper.ui.screen.usb.UsbUpdateCard(onOpen = openUsbImport, scale = metrics.scale)
                }
            }
        }
    }
    // A running music sync or map download: one pill on the idle map (percentage, time left, speed, a thin bar), in
    // room NavLayout.idleSlots leaves free. Never while navigating, under the start dialog or under a panel
    // (SyncProgressRules.mapCardAllowed); it follows the transfer by itself, so this screen is not recomposed by it
    com.smsoft.carnavigationhelper.ui.composable.SyncMapCard(
        allowed = com.smsoft.carnavigationhelper.ui.sync.SyncProgressRules.mapCardAllowed(mapInFront, navigating, startDialogShown, panelOpen),
        mode = layoutMode,
        screen = screen,
        metrics = metrics,
        wants = com.smsoft.carnavigationhelper.nav.IdleWants(
            informer = overlay.informer && showNowPlaying,
            startDialog = startDialogShown,
            bannerAtTop = idleBannerAtTop,
        ),
        onOpen = { tab ->
            com.smsoft.carnavigationhelper.ui.screen.settings.SettingsLaunch.pendingTab = tab
            navController.navigate(Screen.Settings.route) { launchSingleTop = true }
        },
    )
    // No offline map is installed: a card in the style of the start dialog asks once whether to get the maps now
    if (mapsMissing && mapInFront && !navigating && !startDialogShown && !panelOpen) {
        androidx.compose.foundation.layout.Box(Modifier.fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.Center) {
            com.smsoft.carnavigationhelper.ui.composable.NavTextScale(wide, metrics.scale) {
                com.smsoft.carnavigationhelper.ui.composable.NoMapsPanel(
                    // Coming back from the settings without a map shows the card again (it cannot be dismissed)
                    onGetMaps = {
                        com.smsoft.carnavigationhelper.ui.screen.settings.SettingsLaunch.pendingTab =
                            com.smsoft.carnavigationhelper.ui.screen.settings.SettingsTab.OFFLINE
                        navController.navigate(Screen.Settings.route) { launchSingleTop = true }
                    },
                    modifier = Modifier
                        .padding(vertical = 16.dp)
                        .widthIn(max = minOf(com.smsoft.carnavigationhelper.nav.NavLayout.startDialogMaxWidthDp(layoutMode, screen, metrics), 520f * metrics.scale.coerceAtLeast(1f)).dp)
                        .fillMaxWidth(),
                    scale = metrics.scale,
                )
            }
        }
    }
    }
}

// FLAG_KEEP_SCREEN_ON while [enabled] (own navigation running and the setting on); cleared when it ends or the screen goes
@Composable
private fun KeepScreenOnEffect(enabled: Boolean) {
    val context = LocalContext.current
    DisposableEffect(enabled) {
        val window = (context as? android.app.Activity)?.window
        if (enabled) window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
}

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        // Diagnostic: an activity recreation (display change on the head unit) would build the map a second time
        com.smsoft.carnavigationhelper.diag.AnnounceDiagLog.get(applicationContext)
            .event("activity onCreate recreated=${savedInstanceState != null} density=${resources.displayMetrics.densityDpi} size=${resources.displayMetrics.widthPixels}x${resources.displayMetrics.heightPixels}")
        // A new instance has no focus until onResume and (API 29+) the top-resumed callback say so
        com.smsoft.carnavigationhelper.vehicle.AppFocus.reset(android.os.Build.VERSION.SDK_INT >= 29)
        enableEdgeToEdge()
        window.hideSystemBars()
        setContent {
            // One day / night state for the whole app: the setting, or the sun at the position; the system theme
            // only until a position is known
            val dayNight: com.smsoft.carnavigationhelper.ui.theme.DayNightViewModel = hiltViewModel()
            val nightState by dayNight.night.collectAsStateWithLifecycle()
            val night = nightState ?: androidx.compose.foundation.isSystemInDarkTheme()
            val view = androidx.compose.ui.platform.LocalView.current
            androidx.compose.runtime.SideEffect {
                // Dark icons in the system bars over the day map, light ones at night
                androidx.core.view.WindowCompat.getInsetsController(window, view).apply {
                    isAppearanceLightStatusBars = !night
                    isAppearanceLightNavigationBars = !night
                }
            }
            androidx.compose.runtime.CompositionLocalProvider(
                com.smsoft.carnavigationhelper.ui.theme.LocalNight provides night,
            ) {
                CarNavigationHelperTheme(darkTheme = night) {
                    Surface(
                        modifier = Modifier.fillMaxSize()
                    ) {
                        AppNavigation()
                    }
                }
            }
        }
    }

    // Any touch anywhere in the app ends the start countdown (it is only for an untouched, freshly launched app)
    override fun dispatchTouchEvent(ev: android.view.MotionEvent?): Boolean {
        if (ev?.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
            com.smsoft.carnavigationhelper.ui.screen.main.StartCountdownState.send(com.smsoft.carnavigationhelper.ui.screen.main.StartCountdown.Event.UserTouched)
            // The ONLY presence signal of the polling guard: a real finger down. Keys, onUserInteraction, onStart, focus events and programmatic input never count
            com.smsoft.carnavigationhelper.vehicle.UserActivity.touch()
        }
        return super.dispatchTouchEvent(ev)
    }


    // No system bars on any screen. The system can bring them back (the keyboard, another app in front), so they are
    // hidden again whenever the window gets the focus
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) window.hideSystemBars()
    }

    // onStart does NOT touch the dead-man clock and resumes nothing (2026-12-14): only the focus events below resume CAN activity
    override fun onStart() {
        super.onStart()
        com.smsoft.carnavigationhelper.service.AppVisibility.activityStarted = true
    }

    // Focus = RESUMED and top-resumed (split view, a second display, another app on top end it without a stop)
    override fun onResume() {
        super.onResume()
        com.smsoft.carnavigationhelper.vehicle.AppFocus.onResumed(true)
    }

    override fun onPause() {
        com.smsoft.carnavigationhelper.vehicle.AppFocus.onResumed(false)
        super.onPause()
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        com.smsoft.carnavigationhelper.vehicle.AppFocus.onTopResumed(isTopResumedActivity)

    }

    override fun onStop() {
        com.smsoft.carnavigationhelper.vehicle.AppFocus.onResumed(false)
        com.smsoft.carnavigationhelper.service.AppVisibility.activityStarted = false
        super.onStop()
    }

    // Light/dark switches are handled without recreating the activity (configChanges="uiMode"),
    // so a running countdown or startup isn't interrupted. Compose follows by itself, the system bars need this.
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        com.smsoft.carnavigationhelper.diag.AnnounceDiagLog.get(applicationContext)
            .event("activity onConfigurationChanged uiMode=${newConfig.uiMode} density=${newConfig.densityDpi}")
        enableEdgeToEdge()
        window.hideSystemBars()
    }
}
