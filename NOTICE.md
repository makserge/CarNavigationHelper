# Third-party notices

CarNavigationHelper is licensed under the Apache License 2.0 (see `LICENSE`). This file lists what the project uses, under which licence, and the data credits that must be shown. Written 2026-11-13 from the project files. Entries marked **verify** were not confirmed from a file in this project: check them against the upstream licence before any release.

## Data

| Data | Licence and credit | Where it is used | Credit in the app |
|---|---|---|---|
| **OpenStreetMap** (map, routing, addresses; Geofabrik extract of Oberpfalz) | ODbL 1.0. Credit: "© OpenStreetMap contributors" | Map tiles, Valhalla routing tiles, address database | Yes. Map attribution `© OpenMapTiles © OpenStreetMap contributors`; Offline maps screen: "Map data © OpenStreetMap contributors (ODbL). Tiles © OpenMapTiles." (German text too). If you publish a derived database (the address database, the routing tiles), the ODbL share-alike rules apply: **verify** with a licence check before publishing region packs |
| **OpenMapTiles** (tile schema, built by Planetiler's OpenMapTiles profile) | Schema and profile under their own terms (code BSD-3-Clause, design CC BY 4.0, **verify**); credit "© OpenMapTiles" | Map tiles | Yes, same strings as above |
| Natural Earth and OSM water polygons (fetched by Planetiler into the tile build) | Natural Earth: public domain; water polygons: ODbL (**verify**) | Map tiles | Covered by the OpenStreetMap credit; **verify** whether more is needed |
| **Bundesnetzagentur Ladesaeulenregister** (charger database for the EV planner, built by `tools/build_charger_db.py`) | CC BY 4.0. Credit text to use: "Bundesnetzagentur.de" (as noted in the test pack readme; check the exact wording the Bundesnetzagentur asks for, **verify**) | `chargers/chargers-de.sqlite` | **No.** The code has no on-screen credit for the charger data yet. Add one before sharing the app or the database |
| **Autobahn GmbH open API** `https://verkehr.autobahn.de/o/autobahn` (roadworks, warnings, closures) | The code only shows that the app reads `/<road>/services/roadworks`, `/warning` and `/closure`. No terms of use or data licence are stated anywhere in the project: **verify** the terms and any credit duty with Die Autobahn GmbH | Road events on the map and in the banner | No |
| **Photon geocoder** (default `https://photon.komoot.io`, run by komoot) | The code only shows that the text typed in the search and the position rounded to 2 decimals are sent, with `User-Agent: CarNavigationHelper/1.0 (Android)`. Terms of the public service and the licence of its OSM-based data are not stated in the project: **verify** (a fair-use policy may apply to the public server). The server is a setting, you can run your own | Optional online search, off by default | No |
| OSM raster tiles via `tile.openstreetmap.de` (fetched and cached by the Home Assistant add-on, not by the app) | OSM tile usage policy applies (the add-on sends an identifying User-Agent and limits parallel fetches); data ODbL, credit "© OpenStreetMap contributors" | Add-on Trips page | Yes, in the add-on's maps |

## Fonts

- **Noto Sans Regular** glyph ranges (0-255, 256-511, 512-767, 8192-8447) for map labels: SIL Open Font License 1.1 (https://openfontlicense.org). Glyph files taken from https://github.com/openmaptiles/fonts, release v2.0. See `app/src/main/assets/glyphs/NotoSans-Regular/NOTICE.txt`. If you redistribute the glyph files, ship the OFL text with them (**verify**: the licence text itself is not in the project, only the notice).

## Libraries in the app

Versions are from `gradle/libs.versions.toml`. Licence entries marked "(pom)" were read from the POM of the copy in `maven-local/`; the others are from general knowledge and must be checked (**verify**) if you need certainty.

| Library | Version | Licence |
|---|---|---|
| MapLibre Native Android (`org.maplibre.gl:android-sdk`) | 13.5.4 | BSD-2-Clause (pom). Its `maplibre-android-gestures` BSD-2 (pom); `android-sdk-geojson`, `android-sdk-turf` Apache-2.0 (pom); Timber 5.0.1 Apache-2.0 (pom) |
| valhalla-mobile (`io.github.rallista`) with valhalla-models and valhalla-models-config | 0.6.4 / 0.6.0 | MIT (pom). It bundles the **Valhalla** routing engine (MIT, verify the bundled native build's notices) |
| osrm-openapi (`com.stadiamaps`), used by valhalla-mobile | 0.0.10 | BSD-3-Clause (pom) |
| Moshi, Okio, Gson | 1.15.1, 3.9.1, 2.10.1 | Apache-2.0 (pom) |
| AndroidX: core-ktx, core-splashscreen, lifecycle, activity-compose, Compose (BOM 2026.09.00: ui, material3, foundation, material-icons-extended), DataStore, Navigation Compose, Room, WorkManager, Hilt navigation, Fragment | see toml | Apache-2.0 (Fragment: pom; others **verify**, AndroidX is Apache-2.0 as a rule) |
| Media3 (session, ui-compose-material3) | 1.11.1 | Apache-2.0 (**verify**) |
| AndroidX Car App Library (`androidx.car.app:app`, `app-projected`) | 1.8.0 | Apache-2.0 (**verify**) |
| Dagger / Hilt | 2.60.1 | Apache-2.0 (**verify**) |
| Kotlin stdlib, kotlinx-coroutines, kotlinx-serialization | Kotlin 2.4.21, serialization 1.12.0 | Apache-2.0 (coroutines and Kotlin stdlib poms: yes; serialization **verify**) |
| Google Play services location (`play-services-location`) | 21.4.0 | Proprietary, Google APIs / Play services terms; not open source (**verify** terms for redistribution of the APK) |
| BASS audio library, BASSFLAC, BASSAPE (Un4seen Developments), native `.so` and Java bindings in `app/src/main/jniLibs` and `com.un4seen.bass` | as in the folder | Proprietary. Free for non-commercial use only; commercial use needs a licence from Un4seen |
| compose-floating-window (https://github.com/only52607/compose-floating-window), vendored in `library/` | as vendored | Apache-2.0 headers are present in the vendored files (Android Open Source Project header in two files); the upstream licence file is not in `library/`: **verify** and add it |
| Declared but not used by the app code: AppCompat 1.8.0, Google Material 1.14.0 | | Apache-2.0 (**verify**) |
| Test only: JUnit 4.13.2, AndroidX test, Espresso, Compose UI test | | EPL-1.0 (JUnit) and Apache-2.0 (**verify**) |

## Build tools (not part of the app)

| Tool | Licence | Use |
|---|---|---|
| **Planetiler** 0.10.2 | Apache-2.0 | Builds the PMTiles map from an OSM extract |
| pyvalhalla 3.9.1 (Valhalla `valhalla_build_tiles`, `valhalla_build_extract`) | MIT (**verify** the pip package) | Builds routing tiles |
| pyosmium 4.3.2 | BSD-2-Clause (**verify**) | Used by `tools/build_address_db.py` |
| Gradle, Android Gradle Plugin, KSP | Apache-2.0 (**verify**) | Build |

## Related projects (not shipped in the app)

- **Leaflet 1.9.4** (BSD-2-Clause, copy with LICENSE in `ha-media-watcher/media_watcher/app/mediawatcher/static/leaflet/`): bundled in the Home Assistant add-on *Car Media and Trips Hub* for its Trips page. No CDN.
- Add-on Python packages: aiohttp (Apache-2.0, **verify**), mutagen (GPL-2.0-or-later, **verify**). The add-on's image installs `7zip` and `libarchive-tools` from Alpine (their own licences, **verify**).
- **wican-fw** (WiCAN, Meatpi Electronics, GPL-3.0 as stated by its `LICENSE` file and file headers): used only as a reference for hardware pin facts (CAN TX/RX/standby pins and the ADC channel of the 12 V measurement) when judging the owner's board. No wican-fw source code is copied into the app or into the adapter firmware; the firmware's CAN, ISO-TP and UDS code is written from the public standards and the project's own protocol document.
- Adapter firmware (`carnav-adapter-fw`): ESP-IDF (Apache-2.0, **verify**) and its BLE host stack (the roadmap plans NimBLE, Apache-2.0; the actual stack in the build was not checked, **verify**).
