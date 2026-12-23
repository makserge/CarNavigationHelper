# CarNavigationHelper

Android app for a device that lives in the car (the owner's own project, ID.3 in mind). It started as a music player with a "go home / go to work" shortcut for a navigation app. That shortcut now starts its own offline navigation, so no other navigation app is used or needed:

- offline OpenStreetMap map (MapLibre, one vector tile file per region) with an own-position button, day and night style;
- offline routing (Valhalla) with turn banner, spoken prompts (English or German), rerouting and arrival;
- address and place search on the phone (SQLite), with an optional online fallback (Photon, off by default);
- live road events from the German Autobahn API along the route;
- a vehicle dashboard over the own Bluetooth LE OBD2 adapter (the simulated mock adapter was removed on 2026-12-03);
- the vehicle screen has three tabs (Car, Charge, Battery). **Battery**: spread, lowest and highest cell, pack and 12 V values, and **Check** (one tap reads all 108 cells in about 6 adapter batches, about 70 s; it stops when you leave the screen or the car closes; it never repeats by itself) with the **Cells** page (12 x 9 heat map and summary) and the Fault codes page. **Charge**: power, time to full (estimate, no taper model), limit, charger output, socket temperature, cable state. New values (energy, charge limit, 12 V current and temperature, cell numbers, cell SOC, socket, cable, charger) and the Check need adapter firmware 2026-12-08 or newer (capability bit 0x40 for the chunked check); with older firmware they show a dash or are hidden, and the Check is disabled.
- an EV trip planner with charging stops (Bundesnetzagentur charger data, your own tariffs);
- trip recording and upload to the Home Assistant add-on *Car Media and Trips Hub*;
- the music player with content sync from the add-on and a second sync server (unchanged, described further down).

Last checked against the code: 2026-12-03. The app has about **2000 unit tests** (last full run 2026-12-03: all pass). Nothing here has been verified in a real car. On 2026-12-03 the Bluetooth part was tried once on a table: a phone and the adapter on USB power (pairing, reconnect, release, speed of the link). The adapter was not yet tried with the car box. Test steps: `reviews/TEST-STEPS-2026-11-13.md`. Privacy details: section "Privacy: what leaves the phone". Third-party licences: [NOTICE.md](NOTICE.md).

## Feature status (honest)

| Mark | Meaning |
|---|---|
| EMULATOR | Tested by hand on the Android 17 emulator |
| UNIT | Code and unit tests exist; never run on a screen or a phone by the author |
| NEEDS HW | Needs the car or the adapter hardware; not testable otherwise |

| Feature | Status | Notes |
|---|---|---|
| Start dialog "Start automatic trip" over the map (countdown, one button: Cancel), music in the background | UNIT | Reworked after the emulator test. Player, vehicle and settings buttons are on the map |
| Offline map (PMTiles, Oberpfalz), labels, own position | EMULATOR | Noto Sans glyphs bundled. Only Oberpfalz exists |
| Region catalogue and download (map, routing, addresses) | EMULATOR (map file over an adb tunnel) | Background download with a notification, Wi-Fi only unless switched, resume, one install at a time with a queue, cancel, weekly update check: UNIT. Needs your own map server: no hosting exists |
| Offline routing (Valhalla), route line, banner, progress | EMULATOR | Replayed GPS track, 55.9 km test route |
| Address and place search (offline, SQLite FTS4) | EMULATOR | "Bahnhofstr. 5 Amberg" found and routed |
| Online search fallback (Photon) | UNIT | Off by default, never used against a live server |
| Voice prompts (EN, DE), install-voice hint | UNIT | The emulator has no text-to-speech engine: never heard on any device |
| Rerouting, arrival announcement | UNIT | Not seen at runtime |
| Navigation foreground service (screen off, Stop action) | UNIT | Needs a phone test |
| Keep screen on while navigating | UNIT | Setting, default on |
| Long press asks before replacing a running route | UNIT | |
| Road events (Autobahn API) | UNIT | On by default; first live use against the real API still to come |
| Real adapter over BLE: pairing (Just Works, no code), reconnect, **Release adapter**, dashboard, fault codes | TABLE | Pairing, reconnect after Bluetooth off/on, and the release by Bluetooth command and by the adapter's web page were tried on a table with a phone (2026-12-03). Not tried in a car or with the box. Telemetry and the fault-code screen need the car |
| EV trip planner (sheet, operators, tariffs, stops, banner) | UNIT | Never looked at on a screen. Button hidden until "Offer EV trips" is switched on |
| Battery setting 45 (48) / 58 (62) / 77 (82) kWh net (gross), or Custom | UNIT | Default 58 kWh. Custom: digits only, up to 3, 1 to 999 kWh |
| Charger data (Bundesnetzagentur register) | UNIT | Built weekly by the Home Assistant add-on and pulled weekly by the app (not yet checked end to end); no prices, no live status |
| Trip recording and upload to Home Assistant | UNIT | Not yet checked end to end with a real phone and the add-on |
| German UI strings | UNIT | All 704 English strings have a German translation |
| Floating button over other apps | works as before | Old behaviour, tested on emulator in earlier rounds. Shown while the app is in the background; Back on the main screen keeps it only while a route runs |
| Music player, content sync, second sync server | tested on emulators in earlier rounds | Real LAN and headset checks still manual |

## What you must supply (the app ships no map data)

Everything below goes into the app's external files folder: `/sdcard/Android/data/com.smsoft.carnavigationhelper/files/`. Android 11+ may refuse `adb push` there on some phones; then use the region download from your own map server instead.

| Data | Folder | File | Built with |
|---|---|---|---|
| Map | `maps/` | `<region>.pmtiles` (OpenMapTiles schema) | Planetiler, see `tools/README_REGION_PACKS.md` |
| Routing tiles | `routing/` | `<region>-tiles.tar` (Valhalla tile extract) | `valhalla_build_tiles` and `valhalla_build_extract` (pyvalhalla), same README. The app uses the largest `.tar` in the folder: one region at a time, routes cannot cross region boundaries |
| Address and places | `places/` | `<region>-places.sqlite` | `tools/build_address_db.py INPUT.osm.pbf OUTPUT.sqlite` (needs pyosmium), contract in `tools/ADDRESS_DB.md` |
| Chargers | `chargers/` | any `*.sqlite` | Updated automatically: the add-on builds the Germany database from the Bundesnetzagentur Ladesaeulenregister CSV every 7 days and the app pulls it weekly (`/api/resources/manifest`). Manual fallback: `tools/build_charger_db.py INPUT.csv OUTPUT.sqlite` (standard library only), contract in `tools/CHARGER_DB.md`. `tools/make_synthetic_chargers.py` writes 25 invented sites for demos: never for real trips |
| Region catalogue | app asset `app/src/main/assets/regions.json` | version 2, one entry per region with `files[]` (kind, name, url, bytes, sha256, optional `transfer`) | `tools/build_region_pack.py` copies the files, computes size and SHA-256, writes the `.gz` transfer files and merges the entry |

Region packs are served by any static web server (`cd packs && python -m http.server 8080`). In the app: Settings, Offline maps, type the server address (`http://<pc>:8080`), then Download. Each file is checked for size and SHA-256 and installed atomically. The shipped `regions.json` lists only Oberpfalz (map 66 MB, routing 108 MB, addresses 49 MB). The charger database for Germany is about 22 MB in the test pack. A test pack with Oberpfalz data and a push script is in `test-pack-1600/` (see its README).

**Compressed transfer (optional `transfer`).** A file entry may carry `"transfer": {"encoding": "gzip", "url": "<name>.gz", "bytes": N, "sha256": "<SHA-256 of the .gz bytes>"}`; `url`, `bytes` and `sha256` of the entry itself still describe the plain file that is installed. `tools/build_region_pack.py` writes it for routing and places (never for maps: their tiles are already compressed), the Home Assistant add-on advertises `routing.tar.gz` / `places.sqlite.gz` the same way. The app downloads the `.gz` (resumable, parallel ranges as for plain files), checks its size and SHA-256, unpacks it to `<name>.unpack` in the target folder, checks the size and SHA-256 of the plain result and renames it over the target in one atomic step. It uses the compressed file only when it is smaller than the plain one; a `transfer` it does not understand (unknown encoding, bad values) is ignored and the plain file is downloaded. Free space needed: the rest of the `.gz` plus the plain size plus 50 MB. Progress is shown in installed bytes. Keep the plain files on the map server next to the `.gz` files: older apps ignore `transfer` and download the plain `url`.

## Settings overview (gear icon on the map)

Settings has tabs: Navigation, Voice & audio, Map, Road events, Offline data, Electric vehicle, Vehicle adapter, Home Assistant sync, Music, About.

| Tab | Setting | Default | Notes |
|---|---|---|---|
| Navigation | Countdown timer | 15 s | Countdown of the start dialog. 0 = no automatic trip |
| Navigation | Home and work latitude/longitude | the author's own places (code defaults) | Set your own before using the automatic trip. "Use current location" buttons fill them |
| Navigation | Online address search | off | Photon fallback and server address (default `https://photon.komoot.io`). The list of recent destinations is also here |
| Navigation | Keep screen on while navigating | on | |
| Voice & audio | Music sound | gain 6 dB | Gain 0 to 12 dB, balance, equaliser with presets. Gain and equaliser boosts raise a song only as far as it has headroom (see Volume normalisation) |
| Voice & audio | Voice prompts language | English | English or German; checks that the offline voice is installed, with an install link. Separate from the app's own text, which follows the phone language |
| Voice & audio | Voice (speech engine and voice per language) | system default | Speech engine settings link |
| Voice & audio | Voice volume | 100 % | 0 to 100 %, with a test button |
| Voice & audio | Voice gain | 8 dB | 0 to 12 dB |
| Voice & audio | Music level during announcements | 20 % | 0 to 100 %, steps of 5: the share of its level the music drops to while a prompt is spoken |
| Map | Automatic zoom | on | Zoom out level 14.0 (range 12 to 16.5), zoom in level 18.0 (range 15 to 19) |
| Map | Show 3D buildings, Show speed limit | on, on | |
| Map | Route type | Faster | Faster or Shorter (Valhalla `costing_options.auto.shortest`); used for the next route that is calculated |
| Map | Interface size | 100 % | 85 to 150 % |
| Map | Map and interface colours | Automatic | Automatic (night after sunset at the current position), Day or Night |
| Road events | Road events (Autobahn) | **on** | Only while a route is active |
| Offline data | Map server address, region list, download over mobile data (default off), delete, **Import from USB** | | See "Offline maps: installing and updating regions" and "Update from USB" |
| Electric vehicle | "Offer EV trips" | off | Battery of the car, net (gross) kWh: 45 (48), 58 (62) (default) or 77 (82), or Custom: a whole number of kWh, digits only, up to 3 digits (1 to 999). "Preferred operators": mode per operator (Prefer, Neutral, Avoid, Exclude), tariffs, your charging cards, default tariff |
| Vehicle adapter | Pair adapter, Forget adapter, **Release adapter** | | Real adapter over Bluetooth only. Pair: choose the adapter and confirm the Android pairing request (no code). Release: the adapter forgets this device and accepts a new pairing for 10 minutes so another device (the car box) can pair; shown while connected and when the firmware offers it. Also **Adapter firmware** (see "Adapter firmware update (OTA)") |
| Home Assistant sync | Sync address and token, automatic sync, trips, EV settings | | "Upload trips to Home Assistant" is **on, but inactive until the sync address and token are set** (see privacy section). "Include route track in uploads": off |

There is no setting for the navigation app: the app has its own navigation only. The output of the voice prompts is not a setting either (see "Voice prompts").

Player and sync settings (music folder, volume normalisation, content sync, second sync server) are under the gear icon on the player screen and are described further down.

## Starting a trip

1. Install the maps (see above).
2. Automatic trip: after the app starts near home or near work, the dialog **Start automatic trip** shows the chosen route (Go to work or Go home), a countdown bar and one button, **Cancel**. When the countdown ends the own route to that place starts. See "Start flow" below.
3. By hand: use the search field on the map, or long-press the map to choose a destination; if a route is running the app asks first.
4. The route starts from your position; the banner shows the next manoeuvre, distance, remaining distance and arrival time. Spoken prompts need an offline text-to-speech voice (see "Voice prompts").
5. While navigating a foreground notification ("Navigation is running", action **Stop navigation**) keeps location and the vehicle link alive with the screen off. Swiping the app away stops the navigation and the trip recording.
6. With the EV planner switched on, **EV trip** next to **Go** plans charging stops; the battery value comes from the dashboard (live, or simulated and labelled) or a field you fill in.

## Speed limit sign
The limit under the speed badge comes from three layers, in this order (a tagged limit always wins):
1. **The routing tiles.** Numeric `maxspeed` tags of the OSM data, read by Valhalla (`nav/SpeedLimits.kt`). Where the map has no number and the edge is a through road in a dense built-up area, 50 km/h is assumed (inferred).
2. **Zone hints.** The region places databases carry a table `speed_hints` (`tools/build_speed_hints.py`): 30/20/10 zones and living streets from the OSM tags `zone:maxspeed`, `maxspeed:type` and similar.
3. **Built-up hints from the town signs** (`tools/build_builtup_hints.py`, 2026-12-03). Most roads inside villages have no limit in the map; the legal default between the town signs is 50 km/h in all ten countries of the maps (Poland's 60 km/h at night is not used). OSM maps the signs (`traffic_sign=city_limit`, DE:310 and DE:311) as points. The tool joins untagged through roads (primary, secondary, tertiary, unclassified) into chains, splits them at the signs, and marks an interval as built-up when settlement land use (residential, commercial, retail) lies along it. A chain without any sign needs residential land use on both sides. Place areas and boundary relations are never evidence, and residential streets are left out because untagged ones are often 30 zones. The app lays hints into untagged stretches in pieces of about 60 m (`nav/SpeedHints.kt`), so a village inside a long untagged stretch gets its limit.
The sign holds a limit for 300 m or 20 s when the data has none (junctions, short untagged edges) and never invents one.

## Voice prompts

- Each manoeuvre gets at most three prompts: far, near and "now". Their start distance follows the speed (smoothed): the lead time before the manoeuvre (about 30 s, 13 s and 5.5 s) plus the time the phrase takes to speak plus 1 s, turned into metres at the current speed. Limits: far at most 1500 m, near 120 to 900 m, now 60 to 350 m. Without a valid speed (below 2 m/s) 13.9 m/s is assumed. A prompt whose distance has already passed is skipped; only the closest one is spoken. The constants are in `nav/VoicePrompter.kt` (`AnnounceDistances`).
- The speech engine renders each prompt to samples, and every prompt leaves the app the same way: through an `AudioTrack` (stream mode) with the attributes of a navigation app's voice, `USAGE_ASSISTANCE_NAVIGATION_GUIDANCE` and `CONTENT_TYPE_SPEECH`, after a short silent lead-in of 100 to 150 ms (`nav/PromptOutput.kt`, `nav/PromptSinks.kt`), with the voice gain in the samples and a +6 dB LoudnessEnhancer on the track. The audio focus request (transient, may duck, with the navigation guidance attributes) is always made before the track starts, also in a quiet car and next to the app's own music, and given back after the last prompt. A navigation stream that played no prompt for 60 s (or never) is cold: the head unit needs time to open its guidance channel, so the app then waits 500 ms after the focus and uses a longer lead-in before the first word (nothing is played during the wait), and the announce distances allow for that time. There is no setting for speech rate or pitch. The keep-alive stays on the BASS media output.
- Since 2026-12-08 there is no other way out for a prompt (before, a prompt could also play on the BASS media output or be spoken raw by the speech engine, and sounded different each way; the setting **Prompt output** is gone, a stored choice has no effect). If the navigation stream cannot be set up or fails before anything was heard, the same prompt is tried on it once more after 300 ms; if that fails too the prompt is dropped, and the next prompt tries the navigation stream again. A prompt whose render is late waits for it: the clock starts when the engine really starts to synthesize that prompt, a failed render is asked for once more, and only after 8 s the prompt is dropped. A prompt that is next in line and still has no render 3 s (urgent, e.g. "now turn right") or 10 s (routine) after it was handed over is out of date and is dropped too, instead of being spoken late (log line `prompt DROPPED reason=render-deadline|render-failed|stale`). A synthesis that hangs for 4 s is taken out of the engine, and after two such timeouts in a row the speech engine is started anew. While the next prompt is still being rendered and nothing plays, the audio focus is given back and the music comes back up after 1 s. Turn instructions, the arrival sentence, the sentences of an EV trip and the warning of a road event that comes into range soon are rendered ahead, so they normally start without a wait. Each prompt logs what it did: `adb logcat -s AnnounceAudio PromptTrack` shows `out=nav`, `voice=<name>`, `rate=<Hz>`, `enh=on(+600mB)|failed` (whether the +6 dB enhancer attached) and `silent=<ms|never>`. The wake pre-roll (`audio/WakeSignal.kt`, `nav/PathWake.kt`) is used by the announcement prompts (the navigation stream never gets it).
- While a prompt is spoken the music drops to the level of the setting "Music level during announcements" (default 20 %) and comes back afterwards. Voice volume and Voice gain are separate settings.

## Offline maps: installing and updating regions

- Big files (32 MiB and more, which is every map and routing file) are fetched as up to 8 parallel Range requests when the add-on allows it (`X-Max-Streams`, `Accept-Ranges`, a strong ETag or the catalogue SHA-256); an older add-on gets 2 streams, a server without Range gets one stream. One writer fills a preallocated `<name>.part` with positional writes, forces it to disk every 32 MiB from its own thread and records the written ranges in `<name>.part.meta` (same file and lines as before plus `ranges=`, so an older build still reads it); the SHA-256 is computed while the bytes arrive, so the finished file is not read a second time. The map, routing and places files of a pack run at the same time (the big one with most of the streams). The Wi-Fi lock is HIGH_PERF where Android still honours it (it keeps the radio awake in the background). Resume, queue, cancel and the checks of size and SHA-256 are unchanged.
- Downloads run in the background (WorkManager) with a notification that has a **Cancel** action. Only one region installs at a time; the others wait in a first-in-first-out queue ("Queued (position N)"), and the next one starts when the running one ends.
- **Cancel** (on the Regions screen or in the notification) stops the region and removes it from the queue. The partly downloaded files stay, and a later download of the same region resumes them (HTTP Range request, checked by size and SHA-256 at the end); an interrupted install also continues by itself when the network is back.
- Weekly check: after the app starts, if the last successful check is a week old (or there never was one), on an unmetered network (any validated, non-roaming network when "Allow mobile data for owner-requested regions" is on), the app asks the Home Assistant add-on for its region catalogue. It only compares versions and never downloads: an installed region with a newer version is marked **Update available** on the Regions screen, and you start the update with the **Update** button (it joins the same queue). The check time is stored only when the add-on answered, so an unreachable add-on is asked again at the next start.

## Update from USB

Imports offline data from a USB stick: no network, no adb, no system file picker. It covers the region map (`.pmtiles`), routing tiles (`.tar`, also the shared Germany file `germany-<hash>-tiles.tar`), the places database (`.sqlite`) and the charger databases (`chargers/*.sqlite`). It does **not** update the app itself (no APK).

**Folder layout (the same as on Home Assistant).** `carnav-update` holds one folder per region, exactly what the Home Assistant add-on keeps under `/share/car_media_hub/regions/`, so the folders can be copied between the HA share and the stick (both ways) with Explorer or `cp -r`, no tool needed. There is no `MANIFEST.json` any more:

```
carnav-update/<regionId>/manifest.json      id, name, version, routingGroup ...
                         files.json         descriptor of the files below (written last)
                         map.pmtiles        identity (maps are not compressed)
                         routing.tar.gz     gzip stream of the routing tiles (or routing.tar.gz.001, .002, ... when split)
                         places.sqlite.gz   gzip stream of the places database
carnav-update/.resources/chargers/<name>.sqlite + files.json
```

`files.json` (`layout` 1) lists per plain file (`map.pmtiles`, `routing.tar`, `places.sqlite`) its plain `bytes` and `sha256` and how it is stored: `storage.encoding` (`gzip` or `identity`), the stored `bytes`/`sha256` and the `parts` (`file`, `bytes`, `sha256`). A stored object of at most 4 GiB - 1 is one file; a bigger one is cut into numbered parts `<stored name>.001`, `.002`, ... (2 GiB each by default, at most 999), so FAT32 holds everything and a routing file of more than 4 GiB works. Manual recovery: `cat routing.tar.gz.* | gunzip > routing.tar`. A shared routing file (group `germany`) lives once, in the folder of the first region (by id) whose `manifest.json` has that `routingGroup`; it is installed as `<group>-<sha8>-tiles.tar`. See `DESIGN-unified-region-format.md` for the full contract.

Build it on the PC with `python tools/make_usb_pack.py --out <folder> --regions-root <HA share copy>` (or `--region-dir <region folder>`, see `tools/README_REGION_PACKS.md`): stored files are copied byte for byte, plain files are stored (routing and places as gzip, level 6, kept only when it saves 5 % or more), and the finished folder is re-read and verified before the tool reports success. It writes a `README.txt` with the exact target path. `python tools/region_layout.py verify <folder>` checks a folder later, `convert` turns plain files into this layout.

**Older apps and packs.** An app or add-on from before this layout does not read it, and this app does not read an old pack that has only a `MANIFEST.json` (format 1 or 2): the Import screen says "This pack has a format this app does not know. Update the app or build the pack again."

**Where to copy it.** To the app's own folder on the stick: `<stick>\Android\data\com.smsoft.carnavigationhelper\files\carnav-update\` (on the box the stick appears as `/storage/<id>`). This folder needs no permission on Android 13. The app also looks in its own internal folder `/sdcard/Android/data/com.smsoft.carnavigationhelper/files/carnav-update/` (for `adb push`; the app creates this empty folder when it starts, push the files into it: a folder that adb itself creates belongs to the shell and the app can not read it, the screen then says that the pack list could not be read). Format the stick FAT32 (or exFAT): FAT32 holds no file of 4 GiB or more; every stored file is below that (a bigger stored object is split into parts of at most 2 GiB by default), so FAT32 is fine also for a routing file of more than 4 GiB. Copy a region folder completely (all parts, `files.json` last); do not join, rename or unpack the files. There is no folder picker fallback (`ACTION_OPEN_DOCUMENT_TREE`): the box may have none.

**What the app does.** When a volume is mounted (storage broadcast and `StorageVolumeCallback`), when the app starts and when it comes to the front (then it looks again 1.5 s, 6 s, 20 s and 60 s later, so a stick that was already in, with no "mounted" event, is found as well), it reads the region folders (`files.json`) and compares with what is installed. If something is new or different, a non-modal card **USB update found** appears on the idle map (never during navigation); it only offers to open the screen, nothing is imported by itself. The screen is Settings, Offline data, **Import from USB**: one row per file with kind, region, size, installed version and stick version, and a status (New, Newer, Changed, Older, Up to date, File missing, Wrong size). Buttons: **Import** (everything new or changed; an older pack is shown but not preselected; an identical file is skipped), **Import selected (n)** (the check boxes), **Cancel**. While it runs: file n of m, bytes, speed and remaining time; afterwards a result per file. Partial success is normal: one failed file does not stop the others.

**How it installs.** The import is an entry of the install queue (`RegionQueue`, id `usb-import`): it never runs together with a region download or another import, it waits for the running one ("Waiting for the running region download"), and a region you request meanwhile waits for it. It runs as a WorkManager dataSync foreground service with a notification (Cancel action) and a wake lock, so it goes on with the screen off. Each file is copied to `<name>.part` with a `<name>.part.meta` (the same files and format as downloads), the SHA-256 is computed while the bytes stream through (the stick is read once), the part file is fsynced, compared with `files.json` and renamed over the target in one atomic step. A compressed file is unpacked straight from the stick while it is imported: the app reads the parts in order as one stream, checks the size and SHA-256 of every part as it reads it, and writes the plain bytes to `<name>.part`; the compressed parts are never copied to the box. A wrong or damaged part (bad SHA-256, broken gzip data) fails that file and deletes its `<name>.part`; a missing or wrongly sized part is reported as "File missing" / "Wrong size". Any failure (hash mismatch, no space, stick pulled) keeps the old file. An interrupted copy (stick pulled, app killed, box asleep) resumes at the next import: the already copied bytes are compared with the stick while they are hashed (for a compressed file the stick is unpacked again up to that point). Free space needs the installed (plain) file size plus 50 MB, also for a compressed file: nothing compressed is stored on the box. Progress counts plain bytes. The installed file may be larger than 4 GiB (the app's storage is not FAT32). Files get exactly the names of a normal install, and the install records (version and SHA-256 per file) are written as the downloader does, so the Regions screen shows the region as installed, "Update available" stays correct against the Home Assistant catalogue and a later catalogue update works. A shared routing file is recorded for every installed region of its group, and the map layer reloads at once.

**Checks (strict).** Only direct sub folders whose name matches `[a-z0-9][a-z0-9_-]{1,40}` are regions; every name starting with `.` (except `.resources`), HA files such as `want.json` and any unknown file are ignored, links are never followed. One bad entry makes that file (not the whole stick) unusable and logged. `files.json` must have `layout` 1 and at most 1 MiB; keys are exactly `map.pmtiles`, `routing.tar`, `places.sqlite` (chargers: `*.sqlite`), `kind` matches the key, plain `bytes` is positive and below the cap (64 GiB for the region kinds, 512 MB for chargers), `sha256` is 64 hex digits, `storage.encoding` is `gzip` or `identity`, `parts` has 1 to 999 entries named exactly `<stored name>` (one part) or `<stored name>.001`, `.002`, ... in order, each part 1 byte to 4 GiB - 1 with a 64 hex digit SHA-256 and the same size on the stick, `storage.bytes` is the sum of the parts (identity: equal to the plain file); at most 64 files. After unpacking, the plain size and SHA-256 are compared with `files.json`; the unpacked output is capped at the recorded size.

Limits: the shared routing file of Germany is more than 4 GiB plain, an import from a slow stick takes a while (reading and unpacking); the region id `usb-import` is reserved; the stick path and the foreground service have not been run on the real box yet.

## Adapter firmware update (OTA)

Updates the firmware of the owner's ESP32-S3 CAN adapter over Bluetooth LE, from Settings, Vehicle, **Adapter firmware** (shown when the real adapter is selected). It implements the contract `OTA_PROTOCOL.md` **CONTRACT v3 (with the v3.1 notes)** of the adapter project (`carnav-adapter-fw`); it also works with v1 / v2 adapters (v2 added `next_seq` to the Info record; v3 changed only refusal rules and timing). Package extension: `.cnota`. There is no network download in this version: you put the package on the phone or the stick yourself.

**What it does.** Reads the adapter's OTA Info (running version, board, whether the update window is open), lists the packages found, checks the chosen one, sends it in chunks with sequence number and CRC-32 (234 bytes at ATT MTU 247; with a smaller MTU, MTU - 13 bytes: a v3 adapter reports that itself, the app also clamps it for older adapters; if the adapter still refuses the packet size (NAK 0x0124) the app halves it once, then stops with a clear text; below MTU 196 it refuses with a clear text, and a STATUS answered with 0x0108 for a too small MTU is shown the same way), at most 8192 bytes unacknowledged, continues from the adapter's own `next_offset` / `next_seq` when an acknowledgement is missing (a STATUS request, no new BEGIN on a healthy link), resumes after a lost connection, asks the adapter to verify and activate it, restarts the adapter, reconnects, and reports one of: **updated to X** (the new version runs and has confirmed itself), **rolled back to Y** (the adapter fell back to the old image), **new version runs but is not confirmed yet**, **activated, starts at the next restart** (the adapter verified and activated the image but did not restart into it, for example because it refused the restart while the car was awake; it then starts at the next power cycle or when the car next lets the adapter sleep, which a v3 adapter turns into a restart), **failed** with a plain reason (and whether the new firmware may already be activated), or **cancelled** (only when nothing was activated). It never says "the old firmware stays" unless the adapter has shown that nothing was activated: once the activation has been requested, every later reading of the adapter goes through one rule. The new version running means the update went through (the app then waits for its self-test, also when the adapter restarted by itself). A third version is reported as such. "Old firmware" needs the old version running and the adapter's own record that it ended the session (an error code, or a session still open); anything else is "the new firmware may be activated, check the adapter". A package built for mock CAN going onto an adapter with a real-CAN build is flagged with a warning. The app does not verify the Ed25519 signature: the adapter does, before it touches flash, and the screen shows "signature rejected" when it refuses. The app itself refuses obviously wrong files before anything is sent: bad magic or format, a board that has no OTA image, a header with the `TX_ENABLED` flag (a build that can transmit on the CAN bus is never installed over the air), reserved flags or fields set, a truncated or oversized file, an image whose SHA-256 differs from the header, and a package for another board than the connected adapter.

**Safety rules.**
- Never update in a moving car. The screen has a mandatory check box: "The car is parked, ignition off, and I will not drive until the update has finished". Start stays disabled until it is ticked.
- The app refuses to start while a navigation or an EV trip is running, and while the vehicle signals (Status of the adapter) say the car is driving or charging. Without vehicle data only your confirmation counts, and the screen says so.
- The adapter has its own interlocks that the phone cannot override: the update window must be open, the Bluetooth link must be the secure bonded one, the CAN bus must be quiet for 30 s, the 12 V system must not run (13 V or more) and, with a car connected, must read at least 12.2 V for the start, the activation and the restart (CONTRACT v3.1; below 12.0 V a running transfer is stopped, between 12.0 and 12.2 V the app waits and asks again before activating). While a transfer runs the adapter does not go to sleep, and the app sends no command to the vehicle link. A bus frame burst or a running car during the transfer aborts it on the adapter. The screen shows each refusal in words.
- Only one session at a time; the adapter stops its CAN polling for the whole update. The new firmware starts on trial and rolls back by itself if it fails its self-test.
- The adapter takes exactly one Bluetooth connection (the OTA service sits on the same connection as the vehicle service), so the app pauses its vehicle data link while it reads or updates the adapter, waits until that link is really down (plus half a second), tries the first OTA connection up to three times, and brings the vehicle link back afterwards. While a new firmware is on trial the adapter refuses CAN polling; the vehicle link asks for its poll profile again every 15 s (at most 16 times, 4 minutes, per connection) until the Status shows it running.
- An update runs only from your **Start**, once. If Android stops it or the app is killed, it is not started again by itself (the result says "interrupted"); right before connecting the app checks again that the real adapter is paired, no navigation or EV trip runs and the vehicle signals do not say driving or charging, and the adapter's fresh Info must allow the update.

**Where to put packages.** Files `*.cnota` in the folder `carnav-firmware`:
- the app folder on the internal storage: `/sdcard/Android/data/com.smsoft.carnavigationhelper/files/carnav-firmware/` (the app creates it empty; for `adb push`, the same rule as the USB pack folder applies: a folder that adb creates itself can not be read by the app);
- the same folder on a USB stick: `<stick>\Android\data\com.smsoft.carnavigationhelper\files\carnav-firmware\` (found through the same volume scan as the USB import);
- the private files folder of the app (`<files>/carnav-firmware`, for run-as).
The list shows version string, board, size, where it was found, and whether it is newer than what the adapter runs (a package must be newer than both the running version and the adapter's anti-rollback floor). A file that is not usable is listed with the reason. Packages are made on your PC with `tools/ota_sign.py sign` of the adapter project; the signing key never goes to the phone.

**Step by step.**
1. Park the car, ignition off. Settings, Vehicle adapter: pair the adapter (confirm the Android pairing request, no code). The adapter holds one pairing at a time: to hand it to another device use **Release adapter** on the paired device (about a minute, no cable work), or as a last resort the three-plug gesture on the adapter.
2. Copy the `.cnota` file to one of the folders above.
3. Open the update window **on the adapter** (the phone can not do it). Board without a button (the V300): unplug the adapter, plug it in again, wait less than 60 seconds, unplug it and plug it in a second time. The second start opens the window for 15 minutes. Do not repeat it a third time: a third power-up within 60 s deletes the pairing (it opens the re-pair window). A board with a button: hold the button for 3 seconds while a bond exists. The window closes after 15 minutes, on a reboot, and when the bus becomes active.
4. Settings, Vehicle, **Adapter firmware**, **Check adapter**. It must show the running version, the board and "Update window: open".
5. Choose the package, read the safety text, tick the box, tap **Start update**.
6. The screen shows the phase, bytes, speed and time left. The transfer goes on with the screen off (a foreground notification with Cancel, and a wake lock). A lost connection is resumed within the adapter's 60 seconds; **Cancel** aborts the session on the adapter and leaves the old firmware running. Cancel is offered only during the transfer: once the app has asked the adapter to verify and activate the image, the button (and the notification action) is gone, because the adapter may activate the new firmware and a cancel could not undo it. A stop at that point (by Android) is reported from what the adapter says: activated, still the old firmware, or unknown.
7. After the transfer the adapter checks again that the car is off (CONTRACT v3: window open, 12 V not running or unusable, bus quiet, car asleep) before it verifies and activates the image. If it refuses, nothing is activated: the screen names the reason (car awake, bus traffic, battery voltage, window closed), asks again up to 3 times over about 30 seconds and offers **Cancel** again; a condition that persists ends the session on the adapter, and the result says the old firmware stays. The restart is checked the same way: refused, the image stays activated and the result says so. After the restart the new firmware tests itself for at least 60 seconds and up to 3 minutes (it rolls back by itself if the test does not pass by then); the app waits up to 4 minutes before it reports "not confirmed yet". Do not unplug the adapter until then. If the screen says the new version is not confirmed, activated, or that it may run, tap **Check adapter** after a minute and read the running version. Live vehicle data may stay off for those minutes (polling is off while the new firmware is on trial).

**Quick how-to (for later).** New firmware: build, `ota_sign.py sign`, copy the `.cnota` to the stick folder, plug the stick into the box, open the window on the adapter (two power-ups), Settings, Vehicle, Adapter firmware, Check, tick, Start.

Limits: nothing of this has been run against a real adapter or on the real box; the Bluetooth part (`AndroidOtaTransport`) is compiled and unit-tested only through a fake adapter that implements the contract. The OTA connection is a separate GATT client of the app; the adapter allows only one BLE connection, hence the awaited pause of the vehicle link.

### Adapter web page over WiFi (firmware side only, 2026-12-03)

The adapter firmware of the car build (`OTA_WEB_DESIGN.md`) offers its own WiFi `CarNav-XXXX` (XXXX = the last two bytes of the adapter's Bluetooth address = Device Info `hw_id[4..5]`) and a web page at http://192.168.4.1/. The app does not use it and needs no change.
- **When it is up:** from boot, while the car is awake, and for 300 minutes after the car went to sleep. A 12 V reading between 6 V and 12 V closes it at once. It is an **open network (no password) by default**; the owner can set a WPA2 passphrase (8 to 63 characters) on the page and go back to open. There is no token and no time window any more; the Host / Origin / Referer checks stay.
- **The page:** a dashboard like this app's (same signals, stale values greyed), status, a debug log with switchable level and categories (RAM only, quiet after every boot), the update upload, the WiFi settings and **Release bonding**. Fault codes and per-cell voltages are not on the page: they would add a CAN request trigger over an open network.
- **Update upload:** accepts a raw application image, or a `.cnota` package whose image the page cuts out (**the signature is not checked on this path**), only while the car is parked and quiet. The bootloader goes back to the old image when the new one fails its self-test. On an open network anyone who can join it can use this, so set a passphrase.
- **Release bonding** (`POST /api/bond/release`, body `release`) does the same as this app's **Release adapter**; it is refused (409) while the network is open.
- The BLE opcode WIFI_ON of the earlier windowed mode now answers "WiFi is permanent" and sends no credentials.

## Permissions and foreground services

| Permission | Why |
|---|---|
| Display over other apps (`SYSTEM_ALERT_WINDOW`) | Floating button that brings the app back while it is in the background |
| Precise location (`ACCESS_FINE_LOCATION`), approximate location | Own position for navigation, search ranking, trip recording, home/work detection, and Wi-Fi names for automatic sync. Location comes from Google Play services (fused provider), 1 s interval while navigating |
| Location in the background (`ACCESS_BACKGROUND_LOCATION`) | Only asked when a specific Wi-Fi is chosen for automatic sync (Android hides the Wi-Fi name from background work otherwise). The app reads only the network name there. Navigation does not need it: it runs as a foreground service |
| Internet, network state | Road events, online search, map downloads, trip upload, music sync |
| Bluetooth (`BLUETOOTH_SCAN` with `neverForLocation`, `BLUETOOTH_CONNECT`; legacy `BLUETOOTH`, `BLUETOOTH_ADMIN` up to API 30) | Vehicle adapter over BLE. Asked at run time on the vehicle screens |
| Local network (`ACCESS_LOCAL_NETWORK`, "Nearby devices") | Android 17+ only: connections to the add-on and from the second sync server. A map server or Photon server on your LAN may need it too (not verified: the code asks for it only before sync and server actions) |
| Wi-Fi state (`ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE`) | Wi-Fi name for automatic sync, scan while choosing a network |
| Notifications (`POST_NOTIFICATIONS`) | Android 13+: foreground service notices, held-removal notice of the sync, map download notices |
| `WAKE_LOCK` | CPU stays awake for location updates while the navigation service runs (released with it); also used by the second sync server |

| Foreground service | Type | When |
|---|---|---|
| `NavigationService` | location, connected device | While own navigation runs. Persistent notification with **Stop navigation** |
| `AudioPlaybackService` | media playback | Music |
| `ButtonService` | special use | Floating button while the app is in the background |
| `ContentServerService` | special use | Second sync server (off by default) |
| `ContentSyncService` and WorkManager's system service | data sync | "Sync now" and long automatic syncs |

Music files are read only through the folder you picked; no "All files access".

**Backup:** Android backup and device transfer include the settings but not the sync token, the server key and server switch, the trip queue and the open-trip journal (location history), the map, routing, places and charger data, or the trip upload settings. Enter token and key again after a restore.

## Privacy: what leaves the phone

Checked against the code on 2026-11-19. Anything not listed here is not sent. There are no accounts, ads, analytics or crash-reporting libraries in the dependency list. Location comes from Google Play services on the device; the text-to-speech engine is a separate app with its own policy.

| Connection | What exactly is sent | When | Off switch |
|---|---|---|---|
| **Autobahn GmbH open API** `https://verkehr.autobahn.de/o/autobahn` | `GET /<road>/services/roadworks`, `.../warning`, `.../closure` for each autobahn on the route, for example `/A93/services/roadworks`. Only the road name is in the request: no position, no query string, no identifier. Road names are read from the street names of the route's manoeuvres (a name like `A 6/E 50` gives `A6`). Standard HTTP headers plus `User-Agent: CarNavigationHelper/1.0 (Android)`. The provider sees your IP address, the time, and **the set of autobahns on your route**, which tells it roughly where you travel | Only while an own-navigation route exists and Road events is on (default on): at route start, every 5 minutes, and after a reroute onto other roads. Never without a route | Settings, Road events |
| **Photon geocoder** (default `https://photon.komoot.io`, you can enter your own server) | `GET /api/?q=<text you typed>&limit=10&lang=de` (or `en`) and, if the car position is known, `&lat=..&lon=..` with **your current position rounded to 2 decimals (about 1 km)**. It is the position of the car, not the visible map area, and it is left out when unknown. The chosen result is not sent anywhere | Only with the switch on (default off), only when the offline search found nothing or no address data is installed, at least 3 characters, 300 ms after you stop typing: several requests per search are possible | Settings, Online address search (off by default) |
| **Home Assistant add-on** at the sync address you entered (plain `http://` is allowed) | Trip upload `POST /api/trips` with `Authorization: Bearer <sync token>`: a random trip id, start and end time, **start and end position (full precision, as recorded)**, distance, duration, and when a real adapter was connected: energy, battery % at start and end, consumption, outside temperature, vehicle name. The driven route (encoded polyline) is added only if "Include route track in uploads" is on (default off). Mock adapter data is never included | After a finished trip of at least 300 m and 60 s, and every 6 hours, when a network is connected. Redirects are not followed, so the token does not travel to other hosts | Settings, Upload trips to Home Assistant. **It is on by default and starts working as soon as the music sync address and token are filled in**, because both features share them |
| Add-on, music sync | File list and downloads with the same token (existing behaviour) | Sync now, automatic sync | Player settings |
| **Your map server** (address typed in Offline maps; empty by default) | `GET <server>/<file>`: map, routing tiles, address database. Nothing else | Only when you press Download | Do not enter an address |

Not in the code: map tile servers. The map is read from a local PMTiles file and the style has no remote sources. (MapLibre Native itself is not known to send telemetry; not verified here.) Trips are recorded locally during own navigation even when upload is off, in app-private files that are excluded from backup; clear the app data to remove them.

**Cleartext rules:** the manifest sets `usesCleartextTraffic="true"` for the whole app and there is no network security config, so `http://` works everywhere. This is needed for `http://<HA>:8100` and a map server on your LAN. Autobahn and Photon default to `https://`. The app warns in Settings when the sync address is plain http (token and trips travel unencrypted), and shows a warning when "Any Wi-Fi" is combined with an `http://` address. Use `https://`, a VPN or a trusted LAN only. Server addresses must start with `http://` or `https://`.

**The add-on side** (not this app): the add-on's Trips page draws maps with tiles that the add-on fetches from `tile.openstreetmap.de` and caches. The request comes from the Home Assistant host, not the phone, but it tells that tile server which map areas you looked at.

## Known limits

- Only Oberpfalz data exists; no hosting for other regions; routes cannot cross region boundaries; no map data for Nuernberg.
- Voice, rerouting, arrival, the foreground service, background behaviour and the EV planner screens have never been run on a real phone. The vehicle dashboard shows data from the real adapter only (the simulated adapter was removed); the adapter hardware and its firmware on a real CAN bus are untested. Do not leave the adapter plugged into the car until the field test (`reviews/2026-11-12-carnav-field-test-plan.md`) is passed.
- The Autobahn API is used as a free public endpoint; the code does not contain its terms of use. Check the provider's terms yourself.
- No price data for chargers: costs come from your own tariffs and are marked "price estimated". No live availability. The Bundesnetzagentur register is incomplete. The planner has no booking, no payment and no pre-conditioning.
- Trip upload has no home-zone filter: start and end at home are sent as they are. Home and work default coordinates in the code are the author's own places.
- Map labels use the local names only. Every UI string has a German translation (704 English, 704 German). The spoken prompts follow the separate Voice prompts language setting.
- A trip needs at least 300 m and 60 s to be stored.

## Device screen in the car (Android Auto)

For a headless box (Raspberry Pi 4 / CM4) that is the "phone" for wireless Android Auto. The app appears in Android Auto as a navigation app and shows the device's whole current screen, scaled evenly (bars if the aspect ratio differs). No third-party mirroring app is needed. Code: package `carscreen`.

Status: prototype, **NOT tested on a Pi or in a car**. Open points: whether Android Auto lists the sideloaded app in a real car, whether it opens by itself on connect (Android Auto is expected to reopen the last used navigation app; unverified), frame rate on the Pi.

One-time setup over adb:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell appops set com.smsoft.carnavigationhelper PROJECT_MEDIA allow
adb shell appops set com.smsoft.carnavigationhelper SYSTEM_ALERT_WINDOW allow
adb shell settings get secure enabled_accessibility_services
adb shell settings put secure enabled_accessibility_services com.smsoft.carnavigationhelper/com.smsoft.carnavigationhelper.carscreen.MirrorTouchService
adb shell settings put secure accessibility_enabled 1
```

- `PROJECT_MEDIA` = no "share your screen" dialog. `SYSTEM_ALERT_WINDOW` = the capture may start from the background.
- The `settings put` line replaces the whole list of accessibility services. If the `get` line prints other services, append ours with `:`.
- An uninstall clears these grants.

The device needs no lock screen (Android can stop a capture when it locks). In Android Auto's developer settings, "Unknown sources" must be on. Open the app once from Android Auto's launcher in the car.

Touch: tap, scroll, fling, pinch. No long press; a drag starts in the middle of the screen, because Android Auto reports only distances. Back and Home are buttons on the car display.

Content protected against capture (FLAG_SECURE, DRM) is black. Log: `adb logcat -s ScreenMirror`.

## Building

Needs JDK 21 (Android Studio's bundled JBR works) and the Android SDK with platform 37.

```bash
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`. Versions are pinned in `gradle/libs.versions.toml` and the wrapper: Gradle 9.9.0, Android Gradle Plugin 9.5.1, Kotlin 2.4.21, KSP 2.3.12, Hilt 2.60.1, Compose BOM 2026.09.00, DataStore 1.3.0, kotlinx-serialization 1.12.0, Room 2.8.5, Media3 1.11.1, WorkManager 2.12.0, MapLibre Native 13.5.4, valhalla-mobile 0.6.4. `compileSdk` and `targetSdk` are 37, `minSdk` 26.

Offline builds: MapLibre, valhalla-mobile and a few of their dependencies are stored in the project's `maven-local/` folder (see `settings.gradle.kts`), so they need no network. Everything else comes from Google Maven, Maven Central and JitPack, so a machine without network needs a warm Gradle cache that contains exactly these versions. If your cache holds older versions, the five pins that most often differ (Gradle, AGP, Kotlin, DataStore, kotlinx-serialization) have to be lowered to match. The 656-test run was made on a scratch copy with exactly those five pins lowered (Gradle 9.8.0, AGP 9.4.1, Kotlin 2.4.20, DataStore 1.2.1, kotlinx-serialization 1.11.0) because the machine could not download; the working copy was not changed.

The location constants of the start flow are at the bottom of [MainViewModel.kt](app/src/main/java/com/smsoft/carnavigationhelper/ui/screen/main/MainViewModel.kt).

## Start flow (app launch, music, automatic trip)

1. The app starts (for example automatically when the device connects to the car).
2. The music player starts a shuffled playlist from your music folder.
   - Pressing **Next** (in the app, the media notification or the car's buttons) blacklists the song that was playing: it disappears from the track list, is never played again and the next song starts (also when the music was paused). The thumb-down button on a row of the track list blacklists any song the same way, but keeps the music playing or paused as it was. A song that ends by itself, **Previous** and Next after the last song has ended don't blacklist anything.
   - With **Volume normalisation** on, all songs play at the same loudness (target −18 LUFS, EBU R128). Each song gets one fixed gain, never more than its peak allows, and no compression. The loudness and the peak are measured once per song in the background and stored (also with normalisation off); the playing song and the one that plays next (also with shuffle) are measured first, and a song not measured yet starts at an estimate and glides to its exact level once measured.
   - **Headroom**: the music sound gain (6 dB by default), the player's Gain slider and equaliser boosts come on top of that gain. Together they raise a song above full scale only while it then plays no louder than −12 LUFS, so that only short peaks of dynamic songs reach the soft clipper; a loud master is raised no further than its peak allows, and plays as mastered with normalisation off. An equaliser boost first uses the headroom a song has left, then the song gets quieter by the rest. With the default settings and a flat equaliser nothing changes.
   - The play/pause key of a wired headset or remote is a plain toggle, so a quick double press does not skip and blacklist the song. Replacing the queue (for example after a rescan) keeps the music playing and, if the current song is still in the new queue, its position.
   - Under the song title the screen shows codec and bitrate, e.g. `FLAC · 905 kbps`.
3. The app gets the current location. If no fresh GPS fix arrives within 20 seconds, it uses the last known location, which is fine for a parked car.
4. Near **home** it picks **work** as the destination, near **work** it picks **home** (within about 1 km, `LOCATION_RADIUS = 0.01`°). Anywhere else nothing is started and no dialog is shown.
5. The dialog **Start automatic trip** appears over the map with the chosen route (Go to work or Go home), a bar that empties while the countdown runs (15 seconds by default, setting Countdown timer; 0 means no automatic trip) and one button, **Cancel**. Cancel ends the countdown. So does any touch on the screen, opening another screen, the app going to the background, or a route that starts or ends meanwhile. Only the first launch of the app process arms the countdown; coming back from Settings or the background does not start it again.
6. When the countdown ends the own route to the chosen place starts at once. There is no wait for the internet and no external navigation app.
7. The floating car button is shown while the app is in the background: it appears when the app screen stops and hides when it comes back. It stays on top of other apps. Tapping it brings the app back. It runs in a foreground service with a low-importance "Floating button" notification.

Back on the main screen cancels the countdown and closes the app. The floating button stays only while a route is running and goes when the route ends; without a route it is removed at once.

The player has a shuffle button (off by default, the setting is kept). With shuffle on, the play order is random and no song comes twice before all the others have played; Previous goes back through the songs already played. The song that is loaded is shown over the map as a pill with "Artist - Title" (half of the screen width, a longer text scrolls sideways); a tap opens the player.

The app, its launch screen (logo) and the system bars follow the device's light/dark mode automatically. A switch while the app is open doesn't restart the screen or the countdown. On Android 13+ the launcher icon also supports themed icons.

## Music player and content sync settings

**Player settings** (gear icon on the player screen):
- Music folder, picked with the system folder picker
- **Update content** rescans the folder (audio files in all subfolders). Opens the folder picker if no folder was picked yet. Songs whose files are still there stay blacklisted and keep their measured loudness; songs whose files are gone leave the playlist, and new files are added. A rescan is fast for songs whose file size did not change, since their tags are kept. The running music is not restarted or reshuffled: back on the player screen, new songs are added to the running playlist and removed ones leave it (the playing song plays to its end); playing or paused stays as it was.
  - While it runs, **Stop** ends the scan early and the playlist stays as it was before the scan. The scan keeps running after you press Back, and the settings show its progress and **Stop** again when you reopen them.
- **Volume normalisation** on/off (on by default). Switching applies to the playing song at once.
- **Gain** (−12 … +12 dB, 0 by default, saved to 0.1 dB) is added to every song, also with normalisation off. It is saved when the slider is released and applies to the playing song at once. A positive Gain raises only songs that have headroom for it (see Headroom above): a loud song stays where it is instead of clipping.
- **Blacklist (N)** opens its own screen with the blacklisted songs. The close button next to a song takes it off the list; it is added to the running playlist without restarting the music.

**Content sync** (in Player settings): copies new audio files from the Home Assistant RSS Downloader add-on (or Media Watcher, which serves the same sync API) into the music folder.

Setup: in the add-on's configuration, turn on `sync_enabled`, set `sync_token` to a secret of at least 16 characters (ASCII letters, digits and symbols, no spaces; the app does not save other characters), and restart the add-on. In the car app, enter the add-on address (`http://<HA address>:8100`) and the same value as **Sync token**, then tap **Sync now**. If the music folder was picked with an older version of the app, the app only has read access: **Sync now** then says so and opens the folder picker, pick the same folder again. Sync now runs as a foreground service with a quiet notification, so the copy continues when you leave the app. While a sync runs the button shows **Stop**, also after leaving and reopening the settings, and also for an automatic sync; files already copied are kept and are already in the playlist. The status line shows the progress, then the result and any warnings (an automatic sync is marked as such). On Android 17+ it also says when the Local network permission is missing (see Permissions), with **Open app settings** under it.

Turning on **Automatic sync** asks for the notification permission (Android 13 and newer) so the held-removal notice can appear, and shows a note if notifications are off.

With **Automatic sync** on, the sync runs when the device joins Wi-Fi (unmetered) and the add-on answers, at most once an hour. A long sync runs as a foreground service with a "Copying music from the add-on" notification, so Android does not stop it after about 10 minutes; where Android does not allow that from the background, the sync continues at the next run, and a file whose copy was cut off is tried after the other new files. If the add-on is not reachable or reports a server error, the sync is retried up to three times, 15, 30 and 45 minutes apart, while on Wi-Fi; after that it waits for the next hourly run.

What the sync does:
- The folder structure of the add-on is kept: files go to the same subfolders below the music folder, and sync compares the whole tree. Characters Android storage cannot hold (`" * : < > ? \ |`, control characters) become `_`, very long names are shortened, and an existing folder that differs only in upper/lower case or Unicode form is reused. A file that would collide with such a twin is counted as a conflict instead of being copied as `name (1)`.
- Files are never overwritten. A file with the same name but another size is a conflict and is left alone. Each copy is written as `<name>.sync.part` and renamed when complete; it is kept only if it has the listed size and, when the add-on sends one, the listed SHA-256. If the SHA-256 differs but the next sync downloads exactly the same bytes again, the add-on's checksum is out of date (for example after a tag edit that kept the size) and the file is kept on that second download, so it is not downloaded again every hour. Leftover `.sync.part` files are deleted at the next sync.
- **Fast transfers.** Several files are copied at once (1 to 6, chosen while copying by a controller that adds a stream while the speed grows and backs off on errors, a hot device, navigation or driving; one stream only while the navigation service runs or the vehicle reports driving), over kept-alive connections, with socket reads that fill a 256 KiB buffer and 1 MiB writes. A run of more than 200 MB or 50 files first measures the link with the add-on's `/api/probe` (an older add-on without it just starts with 3 streams). Reading the tags and inserting the playlist rows happens in the background, in batches, while the next files download. Files above 32 MiB are fetched as parallel Range requests into a partial file in the app's `sync-tmp` folder (with a `.part.meta` range map) and copied into the music folder at the end; a stop or a lost connection keeps that partial file and the next run continues it (only with a strong ETag / Last-Modified from the add-on; partial files of files that are no longer wanted, or a week old, are removed). An older add-on without Range or `X-Max-Streams` keeps working with plain single-stream downloads. The Wi-Fi and wake locks are held for the whole run (also in the background; HIGH_PERF where Android still honours it). Per-file timings, the chosen stream count and the probe result are written to logcat (tag `Transfer.*`) and to a small ring log, `transfer.log` in the app's external files folder. Bytes, speed over 15 s, time left, streams and the current files are available as `ContentSyncRepository.transferProgress` (a `TransferProgress` flow) and in `SyncState.progress`.
- A file the add-on cannot serve (for example 404 because it was deleted meanwhile) is counted as failed and the sync goes on. A server error (5xx) or a lost connection ends the run early; what was copied is kept.
- On Android 17+ the Local network permission is checked first (see Permissions). Without it nothing is tried, since every connection would only time out: the status says the permission is missing, with **Open app settings** under it, and an automatic sync does not retry in between (the next hourly run checks again).
- If the music folder is not available (the SD card was taken out, or the folder was moved or renamed), the sync stops before it asks the add-on anything, and the status says so. Nothing is lost: the sync's list of its files is kept as it was, so when the card is back, or the folder is picked again, the sync carries on and still removes and counts those files. An automatic sync tries again up to three times, 15, 30 and 45 minutes apart. The sync's records belong to one music folder: when you pick another folder, the old records are dropped, those files become your own files and are never removed, and the status says so. A write error in the middle of a run (the card pulled while copying) ends the run the same way, with the files already copied kept; it is not counted as a lost connection.
- Synced files that the add-on no longer lists (deleted or renamed there) are removed from the device and the playlist. Only files the sync added are ever removed. As a safeguard, when the add-on lists nothing at all, or more than 20 synced files (or a quarter of them, if that is more) are missing at once, nothing is removed and the status says how many files are affected; they are removed only if the next sync reports the same files missing and the hold is at least 30 minutes old for an automatic sync (**Sync now** may confirm at any time). The warning is stored, so the settings show it until that next sync even after the app was closed, and an automatic sync also posts a quiet notification (if notifications are allowed) so there is time to check the add-on. This protects the music on the device when the add-on's storage is offline or its folder changed.
- The playlist follows the sync song by song, so playback, the blacklist and song ids stay as they are; a song being added when the sync is stopped is still added. Each sync also checks that every synced file is in the playlist (it may be missing if the app was killed right after a copy) and adds the missing ones; the folder is rescanned only if adding or removing a song failed or more than 20 synced songs are missing from the playlist.

**Wi-Fi for automatic sync:** under **Wi-Fi network for automatic sync**, tap **Choose network** to pick one of the networks in range (the list shows the last scan at once, the app asks Android for a new scan, and the list refreshes when it is done; Android allows only a few scans every two minutes, so a quick reopen may show the previous list). Automatic sync then runs only when the phone is connected to exactly that network. **Any Wi-Fi** removes the choice. Choosing needs precise location permission and location turned on, because Android only shows network names then; if only approximate location is allowed, the screen says so and **Open app settings** leads to the switch.
- The automatic sync checks the network in the background. On Android 10 and newer, Android shows the Wi-Fi name to an app in the background only with location set to **Allow all the time**. With automatic sync on, a network chosen and that permission missing, the settings show a note with **Allow all the time** (Android 11+ opens the app's location settings page, where you pick it).
- If the name cannot be read when the automatic sync starts (permission missing, or location turned off), the sync does **not** run, because the phone could be on another network. The status says so, and it is tried again up to three times, 15, 30 and 45 minutes apart, then at the next hourly run. A run skipped because of a name mismatch is shown in the status. The Wi-Fi name is stored exactly as listed.
- With **Any Wi-Fi** and an `http://` address, the token is sent unencrypted on every Wi-Fi the phone joins; the settings show a warning then. Choose your home network, or put the add-on behind `https://`.

**Second sync server:** the section asks for the Local network permission before starting. Under **Second sync server**, set the port (default **47831**, 1024-65535) and a **Key** of at least 16 characters (ASCII letters, digits and symbols, no spaces), then turn the switch on; the switch saves the port and key with it. **Apply** saves a changed port or key and restarts a running server. While the server is on, Apply restarts it and needs the Local network permission on Android 17 or newer. Requests need `Authorization: Bearer <key>`. The list is sent newest first, then by name, so cyp copies recent files first. The server serves **every audio file in the music folder** (mp3, flac, wav, ogg, m4a in all subfolders), not only the synced ones: a client such as cyp copies your own music too. It uses the same list and download format as the add-on (`GET /api/v1/files`, `GET /api/v1/files/<name>`); each file is sent with its exact length (`Content-Length`), and empty files, hidden files and the sync's unfinished `.sync.part` copies are never listed. Only devices on a local network are answered (private, link-local and `100.64.0.0/10` addresses, and any address inside the network prefix of one of the phone's own connections, so a home network where devices use global IPv6 addresses works too); connections over mobile data are refused, even from private-looking addresses, and other connections from other addresses, for example from the internet over mobile data, are closed at once and the refused address is written to the app's log (logcat tag `ContentServer`). It runs as a foreground service with a notification and is off by default. The connections are kept alive (several requests per connection, an idle one is closed after 15 s) and a single byte range is understood (`Range: bytes=a-b`, `a-`, `-n`, answer 206 with `Content-Range`, 416 behind the end, `If-Range` with the strong ETag or `Last-Modified`; `Accept-Ranges: bytes`), so a client can resume or fetch a big file with several streams. Up to 8 connections are served at once (`X-Max-Streams: 8` on every answer), the answers are marked DSCP CS1 (the Wi-Fi background class) and `GET /api/probe?mb=N` sends N MiB (1 to 256, default 32) of random bytes from memory for a client's bandwidth measurement. The folder listing is cached: a file request is answered from the cache while the folder is walked again in the background, so the walk (every 30 s) never holds up a transfer; a file name the cache does not know waits for a new walk (at most every 5 s). While a request runs, it holds a wake lock and a Wi-Fi lock so it keeps answering with the screen off. If it cannot start (no music folder picked, an invalid key, the port is in use, or on Android 17+ the Local network permission is missing), a message says why and the switch turns itself off. A server that was on starts again whenever the app is opened: Android 12+ refuses to start a foreground service in a process that was started in the background (for example by the hourly sync), so the app tries again each time it comes to the foreground. The settings show what the server really does under the switch: *Running on port N*, or, if the switch is on and the server is still not running after a few seconds, *Switched on, but not running.* with **Start now**.

**Storage limit:** the **Max synced music** slider (1–90%, default 20%) sets how much of the music volume synced files may use. The sync keeps the newest files (by arrival time on the add-on) that fit in the limit. When new files need room, the oldest synced files that are outside that window are removed first, only as many as needed, so the newest content stays. Only files the sync added are removed; your own files are never touched and do not count against the limit. An automatic sync never waits behind a manual one, and it pauses for 10 minutes after you press **Stop**. A single file larger than the whole limit is skipped (the status shows how many) and does not keep older files out. If old synced files cannot be removed yet (see the safeguard above), the sync stops when the limit is full. The sync also keeps 300 MB free on the device and stops early if it would go below that. Before copying anything it reads the storage's size and free space from the document provider or the volume. If neither can be read it stops with "Cannot read free space on this storage. Nothing was copied." instead of ignoring the quota and the reserve. Album folders that the sync emptied by removing its own files are removed too, but only if they are completely empty. Files cut off by the system are remembered with a count, and the most-interrupted ones are copied last. Lowering the limit takes effect at the next sync. Files are recorded as synced before their copy starts, so a sync that is killed (app update, power loss) does not leave files that the limit no longer covers.

After installing an update that changes the music database, tap **Update content** once. Home/work coordinates and other settings are kept.

## Project structure

```
app/src/main/java/com/smsoft/carnavigationhelper/
  ui/AppNavigation.kt          MainActivity and the navigation graph (Main / Player / Settings / PlayerSettings / Regions / Vehicle / Operators / Blacklist)
  ui/screen/main/              Start dialog, countdown, automatic trip start, navigation and place-search view models
  ui/screen/maps/              Offline maps screen (region list, download)
  ui/map/                      MapLibre layer, map style (OpenMapTiles schema), route and road-event layers
  ui/ev/                       EV settings, EV trip sheet, Preferred operators screen
  ui/screen/player/, player_settings/, blacklist/, settings/   Player, music settings, blacklist, app settings
  nav/                         Navigation controller and session, Valhalla engine and parser, voice prompts, fused location source
  nav/search/                  Offline SQLite search, ranker, Photon fallback
  nav/events/                  Autobahn client, parser, road-event tracker and speech
  nav/ev/                      Energy and charge model, charger database, corridor, planner, EV trip controller
  vehicle/                     Vehicle data model, BLE link and pairing, dashboard UI, fault codes, bond release
  vehicle/ota/                 Adapter firmware update: package parser, OTA session, BLE transport, worker
  trips/                       Trip recorder, queue, serializer, uploader and upload work
  data/maps/                   Region catalogue, downloader (background work), store
  data/usb/                    Update from USB: pack manifest, planner, import engine, worker, stick watcher
  ui/screen/usb/               Import from USB screen and the card "USB update found"
  data/sync/, data/server/     Content sync and the second sync server
  data/database/, data/wifi/, data/network/   Room playlist, Wi-Fi names, Local network permission
  service/                     NavigationService, AudioPlaybackService, ButtonService, ContentServerService, ContentSyncService
  repository/                  DataStore preferences: user_prefs (backed up) and private_prefs (token, key, sync records; not backed up)
  module/                      Hilt modules
app/src/main/java/com/un4seen/bass/  BASS audio library bindings, BassPlayer (Media3 player on top of BASS) and LoudnessAnalyzer
app/src/main/assets/         regions.json, Noto Sans glyphs
app/src/main/jniLibs/        BASS native libraries
library/                     Floating window library (vendored compose-floating-window)
maven-local/                 MapLibre, valhalla-mobile and small dependencies for offline builds
tools/                       Region pack, address database, charger database and USB pack builders (Python) and their README files
```

## Tech stack

Kotlin 2.4, Jetpack Compose (Material 3), Navigation Compose, Hilt, Room, DataStore, WorkManager, Media3 session, Google Play services location, MapLibre Native, Valhalla (valhalla-mobile), kotlinx-serialization, BASS. minSdk 26, targetSdk and compileSdk 37.

## Third-party

See [NOTICE.md](NOTICE.md) for licences and data attributions (OpenStreetMap, OpenMapTiles, Noto Sans, MapLibre, Valhalla, Bundesnetzagentur and more). BASS by Un4seen Developments is free for non-commercial use only; commercial use needs a licence.
