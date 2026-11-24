# Charger database (EV planner, milestone M8)

The app reads every `*.sqlite` file in `getExternalFilesDir("chargers")` (on the phone:
`Android/data/<app id>/files/chargers/`). Several files are allowed (for example one per region); a charger `id` that is
in more than one file is used once (first file by name wins). Files are opened read-only. A missing folder, an empty
folder, a broken file or a missing optional column never crashes the app: the file or column is skipped, and the plan
shows a notice when there is no data at all.

## Schema

```sql
CREATE TABLE chargers (
    id         TEXT PRIMARY KEY,   -- stable site id
    name       TEXT,               -- shown in the plan and spoken ("Next charging stop: ...")
    operator   TEXT,               -- as written by the source; the user's operator settings match on letters and digits only
    lat        REAL NOT NULL,      -- WGS84, required
    lon        REAL NOT NULL,      -- WGS84, required
    max_kw     REAL,               -- highest power at the site, kW
    points     INTEGER,            -- number of charge points (cars at once), default 1
    connectors TEXT,               -- 'CCS:150;Type2:22'
    source     TEXT,               -- origin of the row, informational
    updated    TEXT,               -- ISO date, informational
    motorway   INTEGER             -- optional: 1 when the site is directly at a motorway (service area), else 0
);
CREATE INDEX chargers_lat_lon ON chargers (lat, lon);   -- simple lat/lon index, no R*Tree needed
```

Required columns: `lat` and `lon` (a file without them is ignored). `id` falls back to the SQLite `rowid`. Every other
column is optional and read as NULL when it is missing. Extra columns and tables (for example `meta`) are ignored.
Two single-column indexes (`lat`, `lon`) work as well as the combined one.

## Query

Bounding box only, in SQL:

```sql
SELECT id, name, operator, lat, lon, max_kw, points, connectors, motorway
FROM chargers WHERE lat BETWEEN ? AND ? AND lon BETWEEN ? AND ?
```

(arguments in the order minLat, maxLat, minLon, maxLon; columns that do not exist are replaced by `NULL AS column`).
The corridor selection, thinning and detour estimate are done by the planner (`nav/ev/Corridor.kt`).
The operator list of the "Preferred operators" screen is `SELECT operator, SUM(COALESCE(points,1)) ... GROUP BY operator`
(most charge points first).

## Connector text

`type:kW` parts separated by `;` (a comma is accepted too). Types, case-insensitive: `CCS`/`CCS2`/`Combo` (DC),
`CHAdeMO` (DC), `Type2`/`T2` (AC), `Schuko` (AC); anything else is kept as "other" (AC). A part without `:kW` uses
`max_kw`. Bad parts are skipped.

How a row becomes planner charge points (`ChargerDb.toCharger`):

* DC connectors present: `points` DC points at the highest DC power; if AC connectors exist too, one extra AC point.
* Only AC connectors: `points` AC points.
* No usable connector text: `max_kw` decides, 50 kW and more is one CCS DC connector per point, less is Type 2 AC.
* No valid position, or no power information at all: the row is dropped.
* Access is taken as public; `motorway = 1` sets the planner's `onMotorway` flag (smaller detour).

## Test file

`python tools/make_synthetic_chargers.py out.sqlite` writes 25 SYNTHETIC sites (invented operators `ExampleCharge`,
`DemoPower`, `FakeVolt`, `StadtDemo`, 50 to 350 kW) around Regensburg, along A93 Regensburg-Weiden and A6
Amberg-Nuernberg. Names start with `SYNTHETIC`. Copy the file into the `chargers` folder to try the EV trip on the
phone. It is not real data.

## Real data: automatic

The real database is built by the Home Assistant add-on "Car Media and Trips" itself: every 7 days (add-on option `charger_refresh_days`,
0 = off) it downloads the Bundesnetzagentur Ladesaeulenregister CSV, converts it with a port of `tools/build_charger_db.py` (same schema as
above), checks it and replaces `<region_storage_dir>/.resources/chargers/chargers-de.sqlite` atomically (the Regions page of the add-on
shows the last update and has a "Refresh now" button). The app pulls `/api/resources/manifest` of the add-on weekly (`HaRegionsSync`,
`ResourceSync`) and downloads the file when its SHA-256 changed. Nothing has to be copied by hand.

## Manual build (fallback)

When the add-on has no internet or the Bundesnetzagentur changed its file format (the Regions page says so), build the file on the PC
with `tools/build_charger_db.py INPUT.csv OUTPUT.sqlite` (needs the CSV download) and copy it either into the add-on's
`.resources/chargers/` folder or into the `chargers` folder of the app. The app only depends on the schema above.
