# Region packs

A region in `app/src/main/assets/regions.json` is a pack of up to three files. The app downloads them one after
another from the map server typed in Offline maps, checks size and SHA-256 and installs each file atomically.

| kind    | file                     | built with                     | app folder (`getExternalFilesDir`) |
|---------|--------------------------|--------------------------------|-------------------------------------|
| map     | `<id>.pmtiles`           | planetiler (OpenMapTiles)      | `maps`                              |
| routing | `<id>-tiles.tar`         | pyvalhalla, Valhalla tile extract | `routing`                        |
| places  | `<id>-places.sqlite`     | `tools/build_address_db.py`    | `places`                            |

## Rebuilding the data (read this first)

Three files per region, three tools. Build them on a PC with enough room (Germany: about 4.4 GB OSM extract, 15-25 GB
of temporary routing tiles, 16 GB RAM or more), then check, then pack.

1. **Map** - planetiler (OpenMapTiles profile, maxzoom 14), one `.pmtiles` per region:

   ```
   java -jar planetiler.jar --osm-path=dl/<region>-latest.osm.pbf --output=maps/<region>.pmtiles --download_dir=data/sources
   ```

2. **Places** - `tools/build_address_db.py` (pyosmium), one `.sqlite` per region:

   ```
   python tools/build_address_db.py dl/<region>-latest.osm.pbf places/<region>-places.sqlite
   ```

3. **Routing** - ONE file for a whole country (the app routes with one file), always with `tools/build_routing.py`:

   ```
   pip install pyvalhalla==3.9.1
   python tools/build_routing.py --pbf dl/germany-latest.osm.pbf --work valhalla-work --out routing/germany-tiles.tar
   ```

   The script runs every Valhalla stage (never `valhalla_build_tiles -e ...`), forces `mjolnir.hierarchy` and
   `mjolnir.shortcuts` to true and refuses the result unless it has highway (level 0), main-road (level 1) and
   local-road (level 2) tiles. It prints the SHA-256; a shared routing file is served as `germany-<sha8>-tiles.tar`.

4. **Check** any routing file before it goes anywhere (HA, a map server, a USB stick):

   ```
   python tools/routing_check.py routing/germany-tiles.tar
   ```

   A good Germany file (2026-11-18): level 0 11 tiles, level 1 69, level 2 1033, about 2.45 GB. The broken home build of
   2026-11-23 had level 2 only (867 tiles, 4.7 GB): it loads without an error, but every route longer than a few
   kilometres ends in "No route found" - Valhalla searches local roads only near the start and the destination and needs
   levels 0 and 1 for everything in between. `build_region_pack.py` and `make_usb_pack.py` run this check themselves and
   refuse such a file (`--skip-routing-check` overrides it; do not use it for the car).

5. **Pack**: `build_region_pack.py` (map server / catalogue) or `make_usb_pack.py` (USB stick), see below. On HA, the
   routing file of the `germany` routing group lives in the folder of the region whose `manifest.json` carries
   `"routingGroup": "germany"` (`/share/car_media_hub/regions/baden-wuerttemberg/routing.tar`).

Catalogue format v2 (v1 flat entries with `fileName/sizeBytes/sha256/urlPath` still work and mean "map only"):

```json
{"version": 2, "regions": [{"id": "oberpfalz", "name": "Oberpfalz", "files": [
  {"kind": "map", "name": "oberpfalz.pmtiles", "url": "oberpfalz.pmtiles", "bytes": 65959026, "sha256": "..."},
  {"kind": "routing", "name": "oberpfalz-tiles.tar", "url": "oberpfalz-tiles.tar", "bytes": 107581440, "sha256": "..."},
  {"kind": "places", "name": "oberpfalz-places.sqlite", "url": "oberpfalz-places.sqlite", "bytes": 49041408, "sha256": "..."}]}]}
```

Rules enforced by the app: `kind` is `map`, `routing` or `places` (anything else rejects the region), one file per kind,
`name` is a plain file name with the extension of its kind (no path, no `..`), `url` is relative to the map server
(no `..`, no scheme), `bytes` > 0, `sha256` 64 hex digits.

Compressed transfer (optional). A file entry may also carry a gzip copy for the download:

```json
  {"kind": "routing", "name": "oberpfalz-tiles.tar", "url": "oberpfalz-tiles.tar", "bytes": 107581440, "sha256": "<plain>",
   "transfer": {"encoding": "gzip", "url": "oberpfalz-tiles.tar.gz", "bytes": 41234567, "sha256": "<sha of the .gz bytes>"}}
```

`url`/`bytes`/`sha256` of the entry always describe the plain file that the app installs. `transfer.url` follows the
rules of `url`, `transfer.bytes` > 0, `transfer.sha256` 64 hex digits, `encoding` only `gzip`. A new app downloads the
`.gz` when it is smaller than the plain file, checks it, unpacks it in the target folder and checks the plain result
before the atomic install; an invalid or unknown `transfer` is ignored (plain download, the region is kept). Older apps
ignore the key. Keep BOTH the plain files and the `.gz` files on the map server.

## Commands used for Oberpfalz

Source data: Geofabrik extract `oberpfalz-latest.osm.pbf` (about 86 MB), saved as `dl/oberpfalz/oberpfalz-latest.osm.pbf`.
Run once, nothing here is repeated by the app build. The commands below are reconstructed from the logs of the first
run (`maps-work/planetiler.log`, `valhalla-tiles/build.log`, `valhalla-tiles/extract.log`, `valhalla-tiles/valhalla.json`);
the exact original command lines were not logged, so flags that are not visible in the logs are marked "assumed".

### 1. Map (planetiler 0.10.2, OpenMapTiles profile, maxzoom 14, 4 threads)

```
java -jar dl/planetiler/planetiler.jar --osm-path=dl/oberpfalz/oberpfalz-latest.osm.pbf --output=maps-work/oberpfalz.pmtiles --download_dir=data/sources
```

The log shows `osm_path`, `output`, `threads=4`, `maxzoom=14`, `download_dir=data\sources`. The Natural Earth,
water polygons and lake centerline sources were fetched once into `data/sources` (planetiler `--download`;
`--fetch-wikidata` was not used). Result: `oberpfalz.pmtiles`, 65959026 bytes.

### 2. Routing tiles (pyvalhalla 3.9.1 in `valhalla-env`)

Today: `python tools/build_routing.py --pbf dl/oberpfalz/oberpfalz-latest.osm.pbf --work valhalla-tiles --out
valhalla-tiles/oberpfalz-tiles.tar` does the steps below and checks the result. The original manual commands:

```
valhalla-env\Scripts\valhalla_build_config.exe --mjolnir-tile-dir valhalla-tiles\tiles --mjolnir-tile-extract valhalla-tiles\tiles.tar > valhalla-tiles\valhalla.json   (assumed; the result has admin and timezone empty)
valhalla-env\Scripts\valhalla_build_tiles.exe -c valhalla-tiles\valhalla.json dl\oberpfalz\oberpfalz-latest.osm.pbf  > valhalla-tiles\build.log
valhalla-env\Scripts\valhalla_build_extract.exe -c valhalla-tiles\valhalla.json -v  2> valhalla-tiles\extract.log
```

`build.log`: "valhalla_build_tiles with 4 thread(s)", stage initialize to cleanup, 339072 routable ways, about 8 minutes.
`extract.log`: "Finished tarring 44 tiles to ...\valhalla-tiles\tiles.tar" (the log goes to stderr, PowerShell shows it as an
error, it is not). The profiles driving, bicycle and pedestrian are included in the config. Result: `tiles.tar`,
107581440 bytes, shipped as `oberpfalz-tiles.tar`. The app opens it with valhalla-mobile 0.6.4.

### 3. Places (pyosmium 4.3.2 in `addr-env`)

```
addr-env\venv\Scripts\python.exe tools\build_address_db.py dl\oberpfalz\oberpfalz-latest.osm.pbf addr-env\oberpfalz-places.sqlite
```

Contract of the DB: `tools/ADDRESS_DB.md`. Result: `oberpfalz-places.sqlite`, 49041408 bytes.

### 4. Assemble the pack and the catalogue entry

```
python tools/build_region_pack.py --id oberpfalz --name Oberpfalz --out packs ^
    --map maps-work/oberpfalz.pmtiles --routing valhalla-tiles/tiles.tar --places addr-env/oberpfalz-places.sqlite ^
    --catalogue packs/regions.json
python tools/build_region_pack.py --selftest
```

The script copies the files to `packs/oberpfalz.pmtiles`, `oberpfalz-tiles.tar`, `oberpfalz-places.sqlite`, computes bytes
and SHA-256, prints the entry and merges it into `packs/regions.json`. For routing and places it also writes
`oberpfalz-tiles.tar.gz` and `oberpfalz-places.sqlite.gz` (one deterministic gzip stream: level 6, mtime 0, no file name
in the header, so the same input gives the same bytes) and adds the `transfer` block when the `.gz` is smaller (else the
`.gz` is deleted). Measured: places 50.5 MB -> 15.1 MB. Options: `--gzip-level 1..9` (default 6), `--no-compress` (no
`.gz`, no `transfer`; a stale `.gz` in `--out` is removed). Maps are never compressed. `merge_catalogue` keeps the
`transfer` blocks of the other entries. Upload the `.gz` files together with the plain files. Host the folder with
`cd packs && python -m http.server 8080` and enter `http://<pc-ip>:8080` as the map server in the app. To ship the
catalogue with the app copy the entry into `app/src/main/assets/regions.json`.

## Known limit (roadmap)

Valhalla (valhalla-mobile) opens ONE tile extract. If several routing files are installed the app uses the largest one
(`RoutingFiles.largest`), and the Offline maps screen says that routes cannot cross region boundaries. Ideas, not done:

- merge the tiles of neighbouring regions into one extract on the server (`valhalla_build_tiles` over a merged PBF),
  offered as a "Germany south" pack;
- pick the extract by the route's start point and fall back to NoTiles when the destination is outside it;
- tile-level merge of several `tiles.tar` files on the phone (tiles are independent files, an extract is a tar index),
  which would need a writer for the extract index.

## USB packs (Update from USB)

`tools/make_usb_pack.py` builds the folder `carnav-update` that the app imports from a USB stick (Settings, Offline data,
Import from USB). Standard library only; tests: `python -m pytest tools/tests` (`test_make_usb_pack.py`,
`test_build_region_pack.py`).

```
python tools/make_usb_pack.py --out D:\packs\2026-11-19 --region-dir D:\regions\oberpfalz
python tools/make_usb_pack.py --out D:\packs\x --routing germany-0123456789abcdef-tiles.tar --chargers chargers-de.sqlite
python tools/make_usb_pack.py --out D:\packs\y --map m.pmtiles --places p.sqlite --region-id oberbayern --version 2026-11-19
python tools/make_usb_pack.py --out D:\packs\z --region-dir D:\regions\oberpfalz --part-size 1024 --gzip-level 9
python tools/make_usb_pack.py --out D:\packs\old --region-dir D:\regions\oberpfalz --no-compress
```

- `--out` is required (no default). The tool writes `<out>/carnav-update/` (the files under the catalogue names, plus
  `MANIFEST.json`) and `<out>/README.txt` with the exact target on the stick:
  `<stick>\Android\data\<application id>\files\carnav-update\` (the application id is read from `app/build.gradle.kts`,
  `--package` overrides it).
- `--region-dir` is a region folder named by the region id: `manifest.json` (`version`, optional `id`), `map.pmtiles` or
  `<id>.pmtiles`, `places.sqlite` or `<id>-places.sqlite`, `routing.tar`, `tiles.tar`, `<id>-tiles.tar` or a shared
  `<group>-<hash>-tiles.tar`. The version comes from `manifest.json`, `--version` overrides it. (The tool only assumes the
  `version` key of the region's manifest.json; the layout of the add-on's folders was not available here.)
- Explicit files: `--map`, `--places`, `--routing` (with `--region-id`, or `--routing-group` for a shared file) and
  `--chargers` (repeatable). A shared routing file `<group>-<hash>-tiles.tar` names its own group.
- Size and SHA-256 are computed while copying. An existing non-empty `carnav-update` is not replaced without `--force`;
  `--force` first deletes the tool's own files in it (`MANIFEST.json`, `*.pmtiles`, `*.tar`, `*.sqlite`, `*.gz.NNN`), so
  no stale part of an earlier, bigger build stays behind. Free space is checked first (plain sizes, plus size / 1000 +
  1 MiB per compressed file, plus 64 MiB).
- Compression (default): routing, places and charger files, and any file of 4 GiB or more (also a map), are written as
  ONE gzip stream (level 6, `--gzip-level 1..9`, deterministic) split into `<file>.gz.001`, `.gz.002`, ... of exactly
  `--part-size` MiB (default 2048, 1 to 4095; the last part is shorter; at most 999 parts). Every file on the stick is
  thus below 4 GiB and FAT32 works, also for a routing file of more than 4 GiB. Plain size, SHA-256 and the per-part
  SHA-256 values are computed in the same pass. A file below 4 GiB that gzip does not make smaller is copied plain.
  Maps below 4 GiB stay plain. With at least one compressed item the manifest has `formatVersion` 2 and a `transfer`
  block per compressed item (`encoding`, `bytes` = sum of the parts, `parts[]` with `file`, `bytes`, `sha256`);
  otherwise `formatVersion` 1. README.txt lists per item "compressed, N parts, X bytes on the stick, Y bytes installed".
  A format 2 pack needs an app that knows it: an older app says "This pack has a format this app does not know".
- `--no-compress`: the old plain output (`formatVersion` 1, readable by older apps). A file of 4 GiB or more is then an
  error (FAT32 cannot hold it and the app refuses plain items of 4 GiB or more).
- Manifest format: see README.md, "Update from USB". The app validates it again strictly; the same checks are in
  `data/usb/UsbPack.kt` (`UsbManifestParser`).
