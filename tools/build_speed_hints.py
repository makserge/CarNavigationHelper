#!/usr/bin/env python3
"""Adds the table speed_hints (+ rtree speed_hints_idx) to a region places database.

The Valhalla tiles carry only numeric maxspeed tags. The OSM extract has more: 30/20/10 zones (maxspeed:type,
zone:maxspeed, source:maxspeed = XX:zone30, XX:30 ...), living streets and "urban" ways without a number. This tool
turns those into explicit limits for the gaps (the app lays them into stretches without a tagged limit).

Input: a GeoJSON sequence made with osmium (run build_speed_hints.sh, or by hand):
    osmium tags-filter in.osm.pbf w/zone:maxspeed w/maxspeed:type w/source:maxspeed w/zone:traffic w/highway=living_street -o f.osm.pbf
    osmium export -f geojsonseq --geometry-types=linestring f.osm.pbf -o f.gjs
Usage: build_speed_hints.py --gjs f.gjs --country SI --db <region>-places.sqlite

Rules (only ways WITHOUT a numeric maxspeed; motorway/trunk ways and links are skipped):
  - a zone tag with a number (zone30, zone:30, 30, ...)            -> that number
  - living street (highway=living_street, type living_street/walk) -> LIVING[country] where the law gives a number
  - an "urban" type/zone:traffic                                    -> 50 (built-up limit in all ten countries)
Table: speed_hints(id INTEGER PRIMARY KEY, kmh INTEGER, pts BLOB little-endian int32 pairs lat,lon in 1e-6 degrees),
speed_hints_idx rtree(id, min_lat, max_lat, min_lon, max_lon), meta key speed_hints_count. Re-running replaces the table.
"""
import argparse
import json
import re
import sqlite3
import struct
import sys

# Living street / walking pace limit in km/h where the OSM wiki Default_speed_limits page gives a number
LIVING = {"PL": 20, "SI": 10, "HU": 20, "RS": 10}
SKIP_HIGHWAY = {"motorway", "motorway_link", "trunk", "trunk_link"}
URBAN_KMH = 50
ZONE_RE = re.compile(r"zone[:_]?(\d{1,3})\b", re.I)
TYPE_KEYS = ("maxspeed:type", "source:maxspeed", "zone:maxspeed", "zone:traffic", "maxspeed:type:forward", "maxspeed:type:backward")


def numeric(v):
    return v is not None and re.match(r"^\s*\d", str(v)) is not None


def hint_kmh(props, country):
    """The limit this way implies, or None. props: OSM tags of the way."""
    hw = props.get("highway")
    if hw is None or hw in SKIP_HIGHWAY:
        return None
    if numeric(props.get("maxspeed")):
        return None  # tagged: the tiles have it
    tags = [str(props[k]) for k in TYPE_KEYS if k in props]
    for t in tags:
        m = ZONE_RE.search(t)
        if m:
            return int(m.group(1))
        m = re.search(r"(?:^|[:;])(\d{1,3})$", t)  # zone:maxspeed=DE:30
        if m and "zone:maxspeed" in props and 5 <= int(m.group(1)) <= 130:
            return int(m.group(1))
    living = hw == "living_street" or any("living_street" in t or t.endswith(":walk") or t == "walk" for t in tags) or props.get("maxspeed") == "walk"
    if living:
        return LIVING.get(country)
    if any(re.search(r"(^|[:;])urban$", t) for t in tags):
        return URBAN_KMH
    return None


def way_points(geom):
    if geom.get("type") != "LineString":
        return None
    pts = geom["coordinates"]
    if len(pts) < 2:
        return None
    return pts


def iter_hints(gjs, country):
    """Yields (kmh, [(lon, lat), ...]) for every way of the GeoJSON sequence that implies a limit."""
    with open(gjs, encoding="utf-8") as f:
        for line in f:
            line = line.strip("\x1e\r\n ")
            if not line:
                continue
            feat = json.loads(line)
            pts = way_points(feat.get("geometry") or {})
            if pts is None:
                continue
            kmh = hint_kmh(feat.get("properties") or {}, country)
            if kmh is not None:
                yield kmh, pts


def write_table(db_path, rows):
    """Replaces speed_hints in the places database db_path by rows (kmh, [(lon, lat), ...]). Returns (count, {kmh: n})."""
    db = sqlite3.connect(db_path)
    db.execute("DROP TABLE IF EXISTS speed_hints")
    db.execute("DROP TABLE IF EXISTS speed_hints_idx")
    db.execute("CREATE TABLE speed_hints(id INTEGER PRIMARY KEY, kmh INTEGER NOT NULL, pts BLOB NOT NULL)")
    db.execute("CREATE VIRTUAL TABLE speed_hints_idx USING rtree(id, min_lat, max_lat, min_lon, max_lon)")
    n = 0
    kinds = {}
    for kmh, pts in rows:
        n += 1
        lats = [p[1] for p in pts]
        lons = [p[0] for p in pts]
        blob = b"".join(struct.pack("<ii", round(p[1] * 1e6), round(p[0] * 1e6)) for p in pts)
        db.execute("INSERT INTO speed_hints VALUES(?,?,?)", (n, kmh, blob))
        db.execute("INSERT INTO speed_hints_idx VALUES(?,?,?,?,?)", (n, min(lats), max(lats), min(lons), max(lons)))
        kinds[kmh] = kinds.get(kmh, 0) + 1
    db.execute("INSERT OR REPLACE INTO meta(key, value) VALUES('speed_hints_count', ?)", (str(n),))
    db.commit()
    db.execute("VACUUM")
    db.close()
    return n, kinds


def build(gjs, country, db_path):
    return write_table(db_path, iter_hints(gjs, country))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--gjs", required=True)
    ap.add_argument("--country", required=True, help="ISO code: DE AT PL IT HR SI HU RS BA ME")
    ap.add_argument("--db", required=True, help="existing <region>-places.sqlite (gets the table)")
    a = ap.parse_args()
    n, kinds = build(a.gjs, a.country.upper(), a.db)
    print("%s: %d hints %s" % (a.db, n, dict(sorted(kinds.items()))))
    return 0


if __name__ == "__main__":
    sys.exit(main())
