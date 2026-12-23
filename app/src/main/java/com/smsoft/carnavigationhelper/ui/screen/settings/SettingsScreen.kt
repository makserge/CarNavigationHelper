package com.smsoft.carnavigationhelper.ui.screen.settings

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.EvStation
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Navigation
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.evsync.EvSyncSettingsSection
import com.smsoft.carnavigationhelper.nav.NavLayout
import com.smsoft.carnavigationhelper.trips.TripsSettingsSection
import com.smsoft.carnavigationhelper.ui.composable.ColourModeSetting
import com.smsoft.carnavigationhelper.ui.composable.InterfaceSizeSetting
import com.smsoft.carnavigationhelper.ui.composable.MapSettingsTab
import com.smsoft.carnavigationhelper.ui.composable.NavigationSettingsTab
import com.smsoft.carnavigationhelper.ui.composable.PlayerSettingsPart
import com.smsoft.carnavigationhelper.ui.composable.RoadEventsSettingsTab
import com.smsoft.carnavigationhelper.ui.composable.SettingsDimens
import com.smsoft.carnavigationhelper.ui.composable.SettingsHeader
import com.smsoft.carnavigationhelper.ui.composable.VoiceSettingsTab
import com.smsoft.carnavigationhelper.ui.ev.EvSettingsSection
import com.smsoft.carnavigationhelper.ui.ev.OperatorsContent
import com.smsoft.carnavigationhelper.ui.screen.about.AboutContent
import com.smsoft.carnavigationhelper.ui.screen.blacklist.BlacklistContent
import com.smsoft.carnavigationhelper.ui.screen.maps.RegionsContent
import com.smsoft.carnavigationhelper.ui.screen.usb.UsbImportContent
import com.smsoft.carnavigationhelper.vehicle.ui.AdapterFirmwareContent
import com.smsoft.carnavigationhelper.ui.screen.player_settings.PlayerSettingsContent
import com.smsoft.carnavigationhelper.vehicle.ui.VehicleSettingsSection

/**
 * All settings of the app on one screen with tabs: a vertical tab rail at the left on the wide car screen, a scrolling
 * tab row at the top in portrait. [initialTab] is the tab shown first.
 */
@Composable
fun SettingsScreen(
    initialTab: SettingsTab = SettingsTab.NAVIGATION,
    onVehicleAction: () -> Unit = {},
    onBack: () -> Unit,
) {
    val viewModel: SettingsViewModel = hiltViewModel()
    // A card or a notification may ask for a page inside a tab (SettingsLaunch)
    var encoded by rememberSaveable {
        mutableStateOf(SettingsLaunch.takeStart(initialTab).encode())
    }
    val nav = SettingsNavState.decode(encoded)
    // The pairing screen of the Vehicle adapter tab takes over the whole pane (its own Back and title)
    var pairingOpen by rememberSaveable { mutableStateOf(false) }
    val pairingTakesOver = pairingOpen && nav.detail == null && nav.tab == SettingsTab.VEHICLE
    val focusManager = LocalFocusManager.current
    // A text field of the tab that is left gives up the focus, so the keyboard closes
    val show: (SettingsNavState) -> Unit = { focusManager.clearFocus(); encoded = it.encode() }
    val goBack: () -> Unit = { nav.back()?.let(show) ?: onBack() }
    // Back closes a page inside a tab first, then the settings
    BackHandler(enabled = nav.detail != null, onBack = goBack)

    val configuration = LocalConfiguration.current
    val mode = NavLayout.layoutMode(
        configuration.screenWidthDp.toFloat(),
        configuration.screenHeightDp.toFloat(),
    )

    SettingsSystemBarIcons()
    // Status bar, navigation bar and display cutout. The keyboard is left to the system (it pans the window)
    val bars = WindowInsets.systemBars.union(WindowInsets.displayCutout)
    SettingsTheme {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            if (SettingsTabs.placement(mode) == SettingsTabPlacement.LEFT_RAIL) {
                Row(Modifier.fillMaxSize()) {
                    TabRail(
                        selected = nav.tab,
                        widthDp = SettingsTabs.railWidthDp(configuration.screenWidthDp.toFloat()),
                        insets = bars.only(WindowInsetsSides.Start + WindowInsetsSides.Vertical),
                        onSelect = { show(nav.select(it)) },
                        onBack = onBack,
                    )
                    Column(
                        Modifier.weight(1f).fillMaxHeight()
                            .windowInsetsPadding(bars.only(WindowInsetsSides.End + WindowInsetsSides.Vertical))
                    ) {
                        if (!pairingTakesOver) PaneHeader(nav, showTabTitle = true, onBack = goBack)
                        TabContent(nav, viewModel, show, onVehicleAction, pairingOpen) { pairingOpen = it }
                    }
                }
            } else {
                Column(Modifier.fillMaxSize().windowInsetsPadding(bars)) {
                    // A page inside a tab has its own title with Back: the screen title and the tabs would double it
                    if (nav.detail == null && !pairingTakesOver) Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                        BackButton(onBack)
                        Text(stringResource(R.string.settings), style = MaterialTheme.typography.titleLarge)
                    }
                    if (nav.detail == null && !pairingTakesOver) ScrollableTabRow(
                        selectedTabIndex = nav.tab.ordinal,
                        edgePadding = 8.dp,
                        containerColor = MaterialTheme.colorScheme.background,
                    ) {
                        SettingsTab.entries.forEach { tab ->
                            Tab(
                                modifier = Modifier.heightIn(min = 56.dp),
                                selected = tab == nav.tab,
                                onClick = { show(nav.select(tab)) },
                                text = { Text(stringResource(tabTitle(tab)), maxLines = 1) },
                            )
                        }
                    }
                    if (!pairingTakesOver) PaneHeader(nav, showTabTitle = false, onBack = goBack)
                    TabContent(nav, viewModel, show, onVehicleAction, pairingOpen) { pairingOpen = it }
                }
            }
        }
    }
}

// The vertical tab list of the wide layout: Back and the screen title on top, then one large row per tab
@Composable
private fun TabRail(
    selected: SettingsTab,
    widthDp: Int,
    insets: WindowInsets,
    onSelect: (SettingsTab) -> Unit,
    onBack: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxHeight()
            .background(MaterialTheme.colorScheme.surfaceContainerLowest)
            .windowInsetsPadding(insets)
            .width(widthDp.dp)
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
            BackButton(onBack)
            Text(
                stringResource(R.string.settings),
                style = MaterialTheme.typography.titleLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        // Back and the title stay put; only the tab list scrolls
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
        SettingsTab.entries.forEach { tab ->
            val isSelected = tab == selected
            val content = if (isSelected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = SettingsTabs.RAIL_ROW_DP.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerLowest)
                    .selectable(selected = isSelected, role = Role.Tab, onClick = { onSelect(tab) })
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(tabIcon(tab), contentDescription = null, tint = content, modifier = Modifier.size(28.dp))
                Text(
                    modifier = Modifier.padding(start = 12.dp),
                    text = stringResource(tabTitle(tab)),
                    color = content,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        }
    }
}

// The settings follow the day / night colours: dark icons in the system bars on the light colours, light icons on the
// dark ones. Leaving the screen sets the same again, so the next screen never keeps icons of a state that is over.
@Composable
private fun SettingsSystemBarIcons() {
    val view = LocalView.current
    // The day / night colours may change while the settings are open: the icons go back to what fits them then
    val nightNow = com.smsoft.carnavigationhelper.ui.theme.LocalNight.current
    val night by androidx.compose.runtime.rememberUpdatedState(nightNow)
    DisposableEffect(view, nightNow) {
        val window = (view.context as? Activity)?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        controller?.isAppearanceLightStatusBars = !nightNow
        controller?.isAppearanceLightNavigationBars = !nightNow
        onDispose {
            controller?.isAppearanceLightStatusBars = !night
            controller?.isAppearanceLightNavigationBars = !night
        }
    }
}

@Composable
private fun BackButton(onBack: () -> Unit) {
    IconButton(modifier = Modifier.size(56.dp), onClick = onBack) {
        Icon(
            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
            contentDescription = stringResource(R.string.back),
        )
    }
}

// Title line above the content: the tab name (wide layout only), or Back and the name of the page open inside the tab
@Composable
private fun PaneHeader(nav: SettingsNavState, showTabTitle: Boolean, onBack: () -> Unit) {
    val detail = nav.detail
    if (detail == null && !showTabTitle) return
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = if (detail == null) SettingsDimens.PagePad else 8.dp, end = SettingsDimens.PagePad),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (detail != null) BackButton(onBack)
        Text(
            text = stringResource(if (detail != null) detailTitle(detail) else tabTitle(nav.tab)),
            style = MaterialTheme.typography.titleLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun TabContent(
    nav: SettingsNavState,
    viewModel: SettingsViewModel,
    show: (SettingsNavState) -> Unit,
    onVehicleAction: () -> Unit,
    pairingOpen: Boolean,
    onPairingOpenChange: (Boolean) -> Unit,
) {
    Box(Modifier.fillMaxSize()) {
        when (nav.detail) {
            SettingsDetail.OPERATORS -> OperatorsContent()
            SettingsDetail.BLACKLIST -> BlacklistContent()
            SettingsDetail.USB_IMPORT -> UsbImportContent()
            SettingsDetail.FIRMWARE -> AdapterFirmwareContent()
            null -> when (nav.tab) {
                SettingsTab.NAVIGATION -> ScrollPane { NavigationSettingsTab(viewModel) }
                SettingsTab.VOICE -> ScrollPane { VoiceSettingsTab(viewModel) }
                SettingsTab.MAP -> ScrollPane {
                    MapSettingsTab(viewModel)
                    // Own group: these two are not part of the route settings above
                    SettingsHeader(stringResource(R.string.settings_display_title))
                    InterfaceSizeSetting()
                    ColourModeSetting()
                }
                SettingsTab.ROAD_EVENTS -> ScrollPane { RoadEventsSettingsTab(viewModel) }
                SettingsTab.OFFLINE -> RegionsContent(
                    onOpenSync = { show(nav.select(SettingsTab.SYNC)) },
                    onOpenUsb = { show(nav.open(SettingsDetail.USB_IMPORT)) },
                )
                SettingsTab.EV -> ScrollPane {
                    EvSettingsSection(onOpenOperators = { show(nav.open(SettingsDetail.OPERATORS)) })
                }
                SettingsTab.VEHICLE -> VehicleSettingsSection(
                    onOpenDashboard = onVehicleAction,
                    onOpenFirmware = { show(nav.open(SettingsDetail.FIRMWARE)) },
                    pairingOpen = pairingOpen,
                    onPairingOpenChange = onPairingOpenChange,
                    pane = { content -> ScrollPane(content) },
                )
                SettingsTab.SYNC -> PlayerSettingsContent(
                    part = PlayerSettingsPart.SYNC,
                    onBlacklistAction = {},
                    afterSync = {
                        SettingsHeader(stringResource(R.string.settings_sync_trips_title))
                        TripsSettingsSection()
                        SettingsHeader(stringResource(R.string.settings_sync_ev_title))
                        EvSyncSettingsSection()
                    },
                )
                // Every player setting: library and sync rows
                SettingsTab.MUSIC -> PlayerSettingsContent(
                    part = PlayerSettingsPart.LIBRARY,
                    onBlacklistAction = { show(nav.open(SettingsDetail.BLACKLIST)) },
                )
                SettingsTab.ABOUT -> AboutContent()
            }
        }
    }
}

// The scrolling column of a tab whose rows do not scroll by themselves
@Composable
private fun ScrollPane(content: @Composable ColumnScope.() -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // The content may size itself to the visible part of the pane (the equaliser does)
        CompositionLocalProvider(LocalSettingsPaneHeight provides maxHeight) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(start = SettingsDimens.PagePad, end = SettingsDimens.PagePad, bottom = SettingsDimens.PagePad),
                content = content,
            )
        }
    }
}

/** Height of the visible part of the scrolling settings pane, unspecified outside of one. */
val LocalSettingsPaneHeight = androidx.compose.runtime.compositionLocalOf { androidx.compose.ui.unit.Dp.Unspecified }

private fun tabTitle(tab: SettingsTab): Int = when (tab) {
    SettingsTab.NAVIGATION -> R.string.settings_tab_navigation
    SettingsTab.VOICE -> R.string.settings_tab_voice
    SettingsTab.MAP -> R.string.settings_tab_map
    SettingsTab.ROAD_EVENTS -> R.string.settings_tab_road_events
    SettingsTab.OFFLINE -> R.string.settings_tab_offline
    SettingsTab.EV -> R.string.settings_tab_ev
    SettingsTab.VEHICLE -> R.string.settings_tab_vehicle
    SettingsTab.SYNC -> R.string.settings_tab_sync
    SettingsTab.MUSIC -> R.string.settings_tab_music
    SettingsTab.ABOUT -> R.string.settings_tab_about
}

private fun detailTitle(detail: SettingsDetail): Int = when (detail) {
    SettingsDetail.OPERATORS -> R.string.ops_title
    SettingsDetail.BLACKLIST -> R.string.blacklist_title
    SettingsDetail.USB_IMPORT -> R.string.usb_title
    SettingsDetail.FIRMWARE -> R.string.ota_title
}

private fun tabIcon(tab: SettingsTab): ImageVector = when (tab) {
    SettingsTab.NAVIGATION -> Icons.Default.Navigation
    SettingsTab.VOICE -> Icons.AutoMirrored.Filled.VolumeUp
    SettingsTab.MAP -> Icons.Default.Map
    SettingsTab.ROAD_EVENTS -> Icons.Default.Warning
    SettingsTab.OFFLINE -> Icons.Default.Download
    SettingsTab.EV -> Icons.Default.EvStation
    SettingsTab.VEHICLE -> Icons.Default.Bluetooth
    SettingsTab.SYNC -> Icons.Default.Sync
    SettingsTab.MUSIC -> Icons.Default.MusicNote
    SettingsTab.ABOUT -> Icons.Default.Info
}
