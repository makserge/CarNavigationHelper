package com.smsoft.carnavigationhelper.ui.screen.about

/** Sections of the "About and licenses" page. */
enum class CreditSection { MAP_DATA, ONLINE, COMPONENTS, LIBRARIES }

/** Which credit a row is: the screen maps it to its "used for" text. */
enum class CreditKey {
    OSM, OPENMAPTILES, BNETZA,
    AUTOBAHN, PHOTON,
    MAPLIBRE, VALHALLA, PLANETILER, NOTO_SANS, LEAFLET,
    ANDROIDX, KOTLIN, KOTLINX_SERIALIZATION, HILT, MEDIA3, MOSHI, PLAY_LOCATION, BASS,
}

/** How the license line reads: a license name, "proprietary" or "to be verified" (no claim). */
enum class LicenseKind { NAMED, PROPRIETARY, UNVERIFIED }

/**
 * One data or software credit. [license] is set only for [LicenseKind.NAMED]; entries marked "verify" in
 * NOTICE.md are UNVERIFIED and make no license claim. [attribution] is the credit text the license asks for.
 */
data class Credit(
    val key: CreditKey,
    val section: CreditSection,
    val name: String,
    val kind: LicenseKind,
    val license: String? = null,
    val attribution: String? = null,
)

/** The credits of the "About and licenses" screen (pure, unit-tested). Source: NOTICE.md. */
object AboutCredits {
    /** State of the charger data when the database carries no readable date. */
    const val CHARGER_DATA_FALLBACK_DATE = "2026-09-01"

    private fun named(k: CreditKey, s: CreditSection, name: String, license: String, attribution: String? = null) =
        Credit(k, s, name, LicenseKind.NAMED, license, attribution)

    private fun unverified(k: CreditKey, s: CreditSection, name: String, attribution: String? = null) =
        Credit(k, s, name, LicenseKind.UNVERIFIED, null, attribution)

    val all: List<Credit> = listOf(
        named(CreditKey.OSM, CreditSection.MAP_DATA, "OpenStreetMap contributors", "ODbL 1.0", "OpenStreetMap contributors"),
        unverified(CreditKey.OPENMAPTILES, CreditSection.MAP_DATA, "OpenMapTiles", "OpenMapTiles"),
        named(CreditKey.BNETZA, CreditSection.MAP_DATA, "Bundesnetzagentur Ladesäulenregister", "CC BY 4.0", "Bundesnetzagentur.de"),
        unverified(CreditKey.AUTOBAHN, CreditSection.ONLINE, "Autobahn GmbH open API"),
        unverified(CreditKey.PHOTON, CreditSection.ONLINE, "Photon (komoot)"),
        named(CreditKey.MAPLIBRE, CreditSection.COMPONENTS, "MapLibre Native", "BSD-2-Clause"),
        named(CreditKey.VALHALLA, CreditSection.COMPONENTS, "Valhalla and valhalla-mobile", "MIT"),
        named(CreditKey.PLANETILER, CreditSection.COMPONENTS, "Planetiler", "Apache-2.0"),
        named(CreditKey.NOTO_SANS, CreditSection.COMPONENTS, "Noto Sans glyphs", "SIL OFL 1.1"),
        named(CreditKey.LEAFLET, CreditSection.COMPONENTS, "Leaflet", "BSD-2-Clause"),
        unverified(CreditKey.ANDROIDX, CreditSection.LIBRARIES, "AndroidX (Compose, Room, WorkManager, DataStore, Navigation, Lifecycle)"),
        named(CreditKey.KOTLIN, CreditSection.LIBRARIES, "Kotlin standard library and kotlinx.coroutines", "Apache-2.0"),
        unverified(CreditKey.KOTLINX_SERIALIZATION, CreditSection.LIBRARIES, "kotlinx.serialization"),
        unverified(CreditKey.HILT, CreditSection.LIBRARIES, "Dagger and Hilt"),
        unverified(CreditKey.MEDIA3, CreditSection.LIBRARIES, "Media3"),
        named(CreditKey.MOSHI, CreditSection.LIBRARIES, "Moshi, Okio, Gson", "Apache-2.0"),
        Credit(CreditKey.PLAY_LOCATION, CreditSection.LIBRARIES, "Google Play services location", LicenseKind.PROPRIETARY),
        Credit(CreditKey.BASS, CreditSection.LIBRARIES, "BASS audio library (Un4seen Developments)", LicenseKind.PROPRIETARY),
    )

    fun inSection(s: CreditSection): List<Credit> = all.filter { it.section == s }
}
