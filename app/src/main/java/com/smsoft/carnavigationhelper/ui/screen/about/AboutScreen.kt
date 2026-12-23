package com.smsoft.carnavigationhelper.ui.screen.about

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.ui.composable.SettingsDimens
import com.smsoft.carnavigationhelper.ui.composable.SettingsHeader

/** All data credits and licenses on one scrollable page, in sections. */
@Composable
fun AboutContent(modifier: Modifier = Modifier) {
    run {
        Column(
            modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = SettingsDimens.PagePad, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(SettingsDimens.RowGap),
        ) {
            val context = androidx.compose.ui.platform.LocalContext.current
            val version = androidx.compose.runtime.remember {
                try { context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty() } catch (_: Exception) { "" }
            }
            Text(stringResource(R.string.about_version, version), style = MaterialTheme.typography.titleLarge)
            DisplayInfo()
            for (section in CreditSection.entries) {
                SettingsHeader(stringResource(sectionTitle(section)))
                AboutCredits.inSection(section).forEachIndexed { i, c ->
                    if (i > 0) HorizontalDivider()
                    CreditRow(c)
                }
            }
        }
    }
}

/**
 * The "Display" line: size in px, density, size in dp and font scale of the real display (the car box reports values
 * the emulator does not have). The text can be selected and copied.
 */
@Composable
private fun DisplayInfo() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val configuration = androidx.compose.ui.platform.LocalConfiguration.current
    val line = androidx.compose.runtime.remember(configuration) {
        val metrics = context.resources.displayMetrics
        var width = metrics.widthPixels
        var height = metrics.heightPixels
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            // The whole display, with the system bars
            val wm = context.getSystemService(android.view.WindowManager::class.java)
            val bounds = wm?.maximumWindowMetrics?.bounds
            if (bounds != null && bounds.width() > 0) {
                width = bounds.width()
                height = bounds.height()
            }
        }
        com.smsoft.carnavigationhelper.nav.NavLayout.displayLine(width, height, configuration.densityDpi, configuration.fontScale)
    }
    Column(Modifier.fillMaxWidth()) {
        SettingsHeader(stringResource(R.string.about_section_display))
        androidx.compose.foundation.text.selection.SelectionContainer {
            Text(line, style = MaterialTheme.typography.bodyLarge)
        }
    }
}

private fun sectionTitle(s: CreditSection): Int = when (s) {
    CreditSection.MAP_DATA -> R.string.about_section_map_data
    CreditSection.ONLINE -> R.string.about_section_online
    CreditSection.COMPONENTS -> R.string.about_section_components
    CreditSection.LIBRARIES -> R.string.about_section_libraries
}

private fun usedFor(k: CreditKey): Int = when (k) {
    CreditKey.OSM -> R.string.about_used_osm
    CreditKey.OPENMAPTILES -> R.string.about_used_openmaptiles
    CreditKey.BNETZA -> R.string.about_used_bnetza
    CreditKey.AUTOBAHN -> R.string.about_used_autobahn
    CreditKey.PHOTON -> R.string.about_used_photon
    CreditKey.MAPLIBRE -> R.string.about_used_maplibre
    CreditKey.VALHALLA -> R.string.about_used_valhalla
    CreditKey.PLANETILER -> R.string.about_used_planetiler
    CreditKey.NOTO_SANS -> R.string.about_used_noto
    CreditKey.LEAFLET -> R.string.about_used_leaflet
    CreditKey.ANDROIDX -> R.string.about_used_androidx
    CreditKey.KOTLIN -> R.string.about_used_kotlin
    CreditKey.KOTLINX_SERIALIZATION -> R.string.about_used_kotlinx_serialization
    CreditKey.HILT -> R.string.about_used_hilt
    CreditKey.MEDIA3 -> R.string.about_used_media3
    CreditKey.MOSHI -> R.string.about_used_moshi
    CreditKey.PLAY_LOCATION -> R.string.about_used_play_location
    CreditKey.BASS -> R.string.about_used_bass
}

@Composable
private fun CreditRow(c: Credit) {
    Column(Modifier.fillMaxWidth()) {
        Text(c.name, style = MaterialTheme.typography.titleMedium)
        Text(stringResource(usedFor(c.key)), style = MaterialTheme.typography.bodyMedium)
        val license = when (c.kind) {
            LicenseKind.NAMED -> stringResource(R.string.about_license, c.license ?: "")
            LicenseKind.PROPRIETARY -> stringResource(R.string.about_license_proprietary)
            LicenseKind.UNVERIFIED -> stringResource(R.string.about_license_unverified)
        }
        Text(license, style = MaterialTheme.typography.bodyMedium)
        c.attribution?.let { Text(stringResource(R.string.about_attribution, it), style = MaterialTheme.typography.bodyMedium) }
        if (c.key == CreditKey.BNETZA) {
            Text(
                stringResource(R.string.about_data_date, AboutCredits.CHARGER_DATA_FALLBACK_DATE),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}
