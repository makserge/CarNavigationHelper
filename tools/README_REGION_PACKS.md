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
   valhalla-env\Scripts\python.exe tools/routing_routes.py routing/germany-tiles.tar
   ```

   The second command routes Regensburg to Hamburg, Köln and Berlin, München to Kiel and Freiburg to Dresden with
   Valhalla itself (pyvalhalla); all six must be found.

   Reference numbers for Germany: 2026-11-18 file (the one on the box): level 0 11 tiles, level 1 69, level 2 1033,
   2.45 GB; 2026-11-24 build with `build_routing.py` (34 min, 3 threads): level 0 13, level 1 69, level 2 1069, 5.27 GB.
   The broken home build of 2026-11-23 had level 2 only (867 tiles, 4.7 GB): it loads without an error, but every route longer than a few
   kilometres ends in "No route found" - Valhalla searches local roads only near the start and the destination and needs
   levels 0 and 1 for everything in between. `build_region_pack.py` and `make_usb_pack.py` run this check themselves and
   refuse such a file (`--skip-routing-check` overrides it; do not use it for the car).

5. **Pack**: `build_region_pack.py` (map server / catalogue) or `make_usb_pack.py` (USB stick), see below. On HA, the
   routing file of the `germany` routing group lives in the folder of the region whose `manifest.json` carries
   `"routingGroup": "germany"` (`/share/car_media_hub/regions/baden-wuerttemberg/routing.tar.gz`, stored compressed; HA serves the plain name only on demand).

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

## USB packs (Update from USB) - the unified region folder

`tools/make_usb_pack.py` builds the folder `carnav-update` that the app imports from a USB stick (Settings, Offline data,
Import from USB). It is the SAME layout as the Home Assistant add-on's `/share/car_media_hub/regions/`, so a region
folder can be copied between the HA share and the stick directly (Explorer, `cp -r`). Contract:
`DESIGN-unified-region-format.md`. Standard library only; tests: `python -m pytest tools/tests`
(`test_make_usb_pack.py`, `test_region_layout.py`, golden folder `tools/tests/fixtures/unified/`, rebuilt with
`python tools/tests/make_unified_fixture.py`).

```
carnav-update/
  <regionId>/                  [a-z0-9][a-z0-9_-]{1,40}
    manifest.json              id, name{de,en}, bounds, version, source, license, created, routingGroup
    files.json                 layout 1 descriptor, written LAST (atomically)
    map.pmtiles                identity
    routing.tar.gz             gzip, or routing.tar.gz.001 .002 ... when the stored stream is 4 GiB or more
    places.sqlite.gz
  .resources/chargers/<name>.sqlite + files.json
```

`files.json`: `{"layout":1, "created", "writer", "files": {"routing.tar": {"kind", "bytes", "sha256" (of the PLAIN file),
"storage": {"encoding": "gzip"|"identity", "bytes", "sha256" (stored stream), "parts": [{"file","bytes","sha256"}]}}}}`.
A stored object of at most 4 GiB - 1 is ONE file named exactly `<plain name>[.gz]`; a bigger one is cut into
numbered parts `<stored name>.001`, `.002`, ... (2 GiB each by default, at most 999; a single file is never numbered),
so FAT32 works. Manual recovery: `cat routing.tar.gz.* | gunzip > routing.tar`. Gzip is one deterministic stream (level
6, mtime 0, no file name) and is only kept when it saves 5 % or more (files below 1 MiB, maps and chargers stay
identity). Hashes are recorded, never compared with a fresh compression.

```
python tools/make_usb_pack.py --out D:\packs\2026-11-25 --regions-root D:\share-copy\regions --region oberpfalz
python tools/make_usb_pack.py --out D:\packs\all --regions-root D:\share-copy\regions
python tools/make_usb_pack.py --out D:\packs\old --region-dir D:\regions\oberpfalz
python tools/make_usb_pack.py --out D:\packs\y --map m.pmtiles --places p.sqlite --region-id oberbayern --version 2026-11-19
python tools/make_usb_pack.py --out D:\packs\x --routing germany-0123456789abcdef-tiles.tar --chargers chargers-de.sqlite
python tools/region_layout.py verify D:\packs\all\carnav-update
python tools/region_layout.py convert D:\share-copy\regions --dry-run
```

- `--out` is required. The tool writes `<out>/carnav-update/` and `<out>/README.txt` with the target on the stick:
  `<stick>\Android\data\<application id>\files\carnav-update\` (id read from `app/build.gradle.kts`, `--package` overrides).
- Sources: `--regions-root DIR [--region ID ...]` (a HA share or PC copy in this layout: stored files are COPIED byte for
  byte and verified, a stored part bigger than 4 GiB - 1 is re-cut, plain files in it are stored), `--region-dir DIR`
  (one folder, unified or plain: `manifest.json` with `version`, `map.pmtiles`/`<id>.pmtiles`, `places.sqlite`/`<id>-places.sqlite`,
  `routing.tar`/`tiles.tar`/`<id>-tiles.tar`/`<group>-<hash>-tiles.tar`; the folder name is the region id; a hashed
  routing name sets `routingGroup`), explicit `--map/--places/--routing --region-id ID --version V`, `--routing-group G`,
  and `--chargers FILE` (repeatable, to `.resources/chargers/`).
- Shared routing: the file lives once, in ONE folder of the group (the provider: first region by id whose manifest has the
  `routingGroup` and a routing entry). A member region exported alone gets the provider's folder automatically as a
  routing-only folder (`--with-routing-provider`, default; `--no-with-routing-provider` switches it off). Two folders of one
  group that both carry routing are refused.
- `--part-size MIB` (1 to 4095, default 2048), `--gzip-level 1..9`, `--no-compress` (everything identity; a file of 4 GiB
  or more is then an error), `--skip-routing-check` (plain routing sources are checked with `routing_check.py`).
- An existing region folder in `carnav-update` is not replaced without `--force`; `--force` deletes only what the layout
  owns there (region folders with `manifest.json`/`files.json`, `.resources`, an old `MANIFEST.json`), nothing else.
  Free space is checked first (copies and identity files exactly; gzip output part by part while it is written). A failed
  run removes the folders it wrote. Before it reports success the tool re-reads the result: every part (size, sha256), the
  whole stream, and for gzip the unpacked output (size capped at the recorded size, sha256).
- `region_layout.py verify <root> [--region ID]` does that check for any folder (HA share copy, stick).
  `region_layout.py convert <root> [--region ID] [--dry-run] [--keep-plain] [--part-size MIB]` turns the plain files of a folder
  that no running add-on serves into this layout (re-using an existing valid `<plain>.gz` sidecar, deleting a plain file only
  after the stored object was re-read and its unpacked sha256 matched, removing a legacy `transfer.json`). On HA the add-on
  converts by itself, nothing has to be run by hand.
- Old packs (`MANIFEST.json`, formatVersion 1 or 2) are not read by the app any more; build the pack again.
- `build_region_pack.py` (HTTP map server, flat files + `.gz` copies) is unchanged.
