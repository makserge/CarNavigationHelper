package com.smsoft.carnavigationhelper.ui.screen.main

import android.Manifest
import android.content.Intent
import android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import com.smsoft.carnavigationhelper.nav.NowPlayingLogic
import androidx.compose.ui.res.stringResource
import androidx.core.net.toUri
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.github.only52607.compose.core.checkOverlayPermission
import com.github.only52607.compose.core.requestOverlayPermission
import com.google.android.gms.location.LocationServices
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.data.LocationType
import com.smsoft.carnavigationhelper.nav.NavigationState
import com.smsoft.carnavigationhelper.service.ButtonService
import com.smsoft.carnavigationhelper.ui.composable.StartTripPanel
import com.smsoft.carnavigationhelper.ui.composable.DialogPermission

/** Width of the start dialog at scale 1.0: wide enough for the route and the countdown, narrow enough to leave the map. */
const val START_TRIP_PANEL_WIDTH_DP = 520f

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    isForceNavigation: Boolean,
    onPlayAction: () -> Unit,
    wide: Boolean = false,
    /** Widest the start dialog may be: the room between the button column at the right edge and its mirror image. */
    startDialogMaxWidthDp: Float = 560f,
    /** Scale of the map overlay ([com.smsoft.carnavigationhelper.nav.NavMetrics.scale]): the dialog grows with it. */
    scale: Float = 1f,
    /** Tells the map overlay whether the start dialog is on the screen (the search field and the song pill give way). */
    onStartDialogShown: (Boolean) -> Unit = {},
) {
    val viewModel: MainViewModel = hiltViewModel()

    var showDialogOverlayPermission by rememberSaveable { mutableStateOf(false) }
    var showDialogLocationPermission by rememberSaveable { mutableStateOf(false) }
    var openAppSettings by rememberSaveable { mutableStateOf(false) }

    var isLocationEnabled by rememberSaveable { mutableStateOf(false) }

    val isEnabled by ButtonService.serviceStarted.collectAsStateWithLifecycle()
    val activity = LocalActivity.current
    val context = LocalContext.current
    val fusedLocationClient = remember { LocationServices.getFusedLocationProviderClient(context) }
    val locationType: LocationType by viewModel.locationType.collectAsStateWithLifecycle()
    val countdownTimer: Int by viewModel.countdownTimer.collectAsStateWithLifecycle()
    val countdownActive: Boolean by viewModel.countdownActive.collectAsStateWithLifecycle()
    val countdownTotal: Int by viewModel.countdownTotal.collectAsStateWithLifecycle()
    val startProblem by viewModel.startProblem.collectAsStateWithLifecycle()
    val gpsOff by viewModel.gpsOff.collectAsStateWithLifecycle()
    val autoStartEnabled by viewModel.autoStartEnabled.collectAsStateWithLifecycle()
    val homeSet by viewModel.homeSet.collectAsStateWithLifecycle()

    LifecycleResumeEffect(Unit) {
        val overlayPermission = checkOverlayPermission(context)
        if (overlayPermission) {
            val locationPermission = viewModel.checkLocationPermission(context)
            if (locationPermission) {
                ButtonService.start(context)

                if (isForceNavigation) {
                    // Only the first launch of the process arms the start countdown; a resume inside the launch grace
                    // (display change when Android Auto connects) re-arms a countdown that the pause suspended
                    viewModel.appLaunched()
                    viewModel.resumed()
                    viewModel.startNavigationForLocation(fusedLocationClient, context)
                } else {
                    // The launch begins here (Main -> hidden Player -> Main forced): arm the countdown now, the
                    // forced entry starts the position wait
                    viewModel.appLaunched()
                    viewModel.launchPlayer(onPlayAction)
                }
                isLocationEnabled = true
            } else {
                showDialogLocationPermission = true
            }
        } else {
            showDialogOverlayPermission = true
        }
        onPauseOrDispose {
            showDialogOverlayPermission = false
            // The countdown must not fire after the user left the screen, and a later resume does not start it again.
            // The launch entry (not forced) only hands over to the hidden player: that is no leaving
            if (isForceNavigation) viewModel.backgrounded()
            viewModel.cancelCountDownTimer()
        }
    }

    // Main is the only back stack entry, so Back closes the app
    BackHandler(enabled = isEnabled && isLocationEnabled) {
        viewModel.closeApp(activity)
    }

    // The map sits behind the screens (see AppNavigation), so the start dialog is a panel over it. It is part of the
    // compose tree (not a Dialog window) so that the gear, collapse and player buttons of the map, which AppNavigation
    // draws after it, stay above its scrim and tappable. Main(false) only starts the player and shows nothing.
    val navigationState by viewModel.navigationState.collectAsStateWithLifecycle()
    val navigationPicking by viewModel.navigationPicking.collectAsStateWithLifecycle()
    // Not while the own navigation runs or the user picks a destination on the map
    val startPanelAllowed = isForceNavigation && navigationState is NavigationState.Idle && !navigationPicking
    // Only while the automatic start is under way (the countdown runs): the dialog offers no choices, so without that
    // there is nothing to show
    val dialog = StartCountdownRules.dialog(countdownActive, locationType, countdownTotal, startProblem, autoStartEnabled)
    val startPanelShown = startPanelAllowed && dialog != StartCountdownRules.Dialog.HIDDEN
    DisposableEffect(startPanelShown) {
        onStartDialogShown(startPanelShown)
        onDispose { onStartDialogShown(false) }
    }
    // Back closes the app (handled above); before the app is ready it does nothing
    BackHandler(enabled = startPanelAllowed && !(isEnabled && isLocationEnabled)) { }
    if (startPanelShown) {
        // The scrim takes the taps meant for the map below (a tap outside the panel does nothing)
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.32f))
                .pointerInput(Unit) { detectTapGestures { } },
            contentAlignment = Alignment.Center,
        ) {
            // Title, route, seconds and the button label in sizes that read from the driver's seat
            com.smsoft.carnavigationhelper.ui.composable.NavTextScale(wide, scale) {
                StartTripPanel(
                    // The route of a countdown that is over or cancelled is not shown any more
                    route = if (countdownActive) locationType else LocationType.UNKNOWN,
                    state = dialog,
                    problem = startProblem,
                    gpsOff = gpsOff,
                    remainingSeconds = countdownTimer,
                    totalSeconds = countdownTotal,
                    onCancel = viewModel::cancelAutomaticStart,
                    onGoHome = if (StartCountdownRules.goHomeOffered(startProblem, homeSet)) viewModel::goHome else null,
                    // Never wider than the room between the reserved button column at the right edge and its mirror image
                    modifier = Modifier
                        .padding(vertical = 16.dp)
                        .widthIn(max = minOf(startDialogMaxWidthDp, START_TRIP_PANEL_WIDTH_DP * scale.coerceAtLeast(1f)).dp)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    scale = scale,
                )
            }
        }
    }
    if (showDialogOverlayPermission) {
        val context = LocalContext.current
        val lifecycleOwner = LocalLifecycleOwner.current

        DisposableEffect(lifecycleOwner.lifecycle) {
            val observer = object : DefaultLifecycleObserver {
                override fun onResume(owner: LifecycleOwner) {
                    val overlayGranted = checkOverlayPermission(context)
                    if (overlayGranted) {
                        showDialogOverlayPermission = false
                    }
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose {
                lifecycleOwner.lifecycle.removeObserver(observer)
            }
        }
        DialogPermission(
            stringResource(R.string.message_permission_to_draw_on_top_others_apps),
            onConfirm = {
                requestOverlayPermission(context)
            },
            onDismiss = {
                showDialogOverlayPermission = false
            }
        )
    }
    if (showDialogLocationPermission) {
        val launcher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { result ->
            // Denied for good (or only approximate allowed): asking again shows nothing,
            // the permission can be granted only in the app settings then
            openAppSettings = result[Manifest.permission.ACCESS_FINE_LOCATION] != true &&
                    activity?.shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION) == false
            showDialogLocationPermission = false
        }
        DialogPermission(
            stringResource(R.string.message_permission_to_get_location),
            onConfirm = {
                if (openAppSettings) {
                    showDialogLocationPermission = false
                    context.startActivity(
                        Intent(ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri())
                    )
                } else {
                    launcher.launch(arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                    ))
                }
            },
            onDismiss = {
                showDialogLocationPermission = false
            }
        )
    }
}