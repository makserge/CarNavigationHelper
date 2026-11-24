#!/usr/bin/env python3
"""Writes a SMALL SYNTHETIC charger database for testing the EV planner (schema: tools/CHARGER_DB.md).

The sites, operators ('ExampleCharge', 'DemoPower', ...) and powers are INVENTED. Positions are only roughly along
A93 Regensburg-Weiden, A6 Amberg-Nuernberg and around Regensburg. Never use this file for real trips.

Usage: python make_synthetic_chargers.py [output.sqlite]   (default: synthetic-chargers.sqlite)
Standard library only.
"""
import sqlite3
import sys
from pathlib import Path

SCHEMA = """
CREATE TABLE chargers (
    id         TEXT PRIMARY KEY,
    name       TEXT,
    operator   TEXT,
    lat        REAL NOT NULL,
    lon        REAL NOT NULL,
    max_kw     REAL,
    points     INTEGER,
    connectors TEXT,
    source     TEXT,
    updated    TEXT,
    motorway   INTEGER
);
CREATE INDEX chargers_lat_lon ON chargers (lat, lon);
CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT);
"""

# (name, operator, lat, lon, max_kw, points, connectors, motorway)
SITES = [
    # Around Regensburg
    ("Regensburg Nord", "ExampleCharge", 49.0450, 12.1000, 150, 6, "CCS:150;Type2:22", 0),
    ("Regensburg Ost", "DemoPower", 49.0210, 12.1850, 50, 2, "CCS:50;Type2:22", 0),
    ("Regensburg Hbf", "StadtDemo", 49.0100, 12.0990, 50, 4, "CCS:50;Type2:22", 0),
    ("Regensburg West", "ExampleCharge", 49.0200, 12.0200, 300, 8, "CCS:300", 0),
    # A93 Regensburg - Weiden
    ("A93 Hemau Rast", "DemoPower", 49.1100, 12.1100, 150, 4, "CCS:150", 1),
    ("A93 Parsberg Rast", "ExampleCharge", 49.2000, 12.1000, 350, 8, "CCS:350;Type2:22", 1),
    ("A93 Schwandorf Sued", "FakeVolt", 49.2900, 12.1100, 150, 4, "CCS:150", 1),
    ("A93 Schwandorf Nord", "DemoPower", 49.3500, 12.1300, 100, 4, "CCS:100", 0),
    ("A93 Teublitz Rast", "ExampleCharge", 49.4000, 12.1250, 200, 6, "CCS:200;CHAdeMO:50", 1),
    ("A93 Wernberg Rast", "FakeVolt", 49.5300, 12.1700, 150, 6, "CCS:150", 1),
    ("A93 Luhe Rast", "ExampleCharge", 49.6000, 12.1500, 350, 10, "CCS:350", 1),
    ("A93 Weiden Sued", "DemoPower", 49.6450, 12.1650, 75, 4, "CCS:75;Type2:22", 0),
    ("Weiden Zentrum", "StadtDemo", 49.6760, 12.1560, 50, 6, "CCS:50;Type2:22", 0),
    ("Weiden Gewerbegebiet", "FakeVolt", 49.6800, 12.1900, 150, 4, "CCS:150", 0),
    # A6 Amberg - Nuernberg
    ("A6 Amberg Ost", "DemoPower", 49.4400, 11.9200, 150, 4, "CCS:150", 1),
    ("A6 Amberg Rast", "ExampleCharge", 49.4350, 11.8600, 300, 8, "CCS:300;Type2:22", 1),
    ("A6 Sulzbach Rast", "FakeVolt", 49.4400, 11.7500, 200, 6, "CCS:200", 1),
    ("A6 Pettenhofen", "ExampleCharge", 49.4300, 11.6000, 150, 4, "CCS:150", 1),
    ("A6 Neumarkt Rast", "DemoPower", 49.2800, 11.4600, 100, 4, "CCS:100", 1),
    ("A6 Allersberg Rast", "ExampleCharge", 49.2600, 11.2300, 350, 12, "CCS:350;Type2:22", 1),
    ("A6 Roth Rast", "FakeVolt", 49.2300, 11.1000, 150, 6, "CCS:150", 1),
    ("Nuernberg Ost", "StadtDemo", 49.4500, 11.1400, 50, 4, "CCS:50;Type2:22", 0),
    ("Nuernberg Messe", "ExampleCharge", 49.4300, 11.1100, 150, 8, "CCS:150", 0),
    # Off the main corridors
    ("Amberg Stadt", "DemoPower", 49.4430, 11.8650, 50, 6, "CCS:50;Type2:22", 0),
    ("Burglengenfeld", "FakeVolt", 49.2000, 12.0400, 50, 2, "CCS:50", 0),
]


def main() -> None:
    out = Path(sys.argv[1] if len(sys.argv) > 1 else "synthetic-chargers.sqlite")
    if out.exists():
        out.unlink()
    db = sqlite3.connect(str(out))
    db.executescript(SCHEMA)
    rows = []
    for i, (name, op, lat, lon, kw, pts, conns, mw) in enumerate(SITES, 1):
        rows.append((f"SYN-{i:03d}", f"SYNTHETIC {name}", op, lat, lon, float(kw), pts, conns, "synthetic", "2026-11-12", mw))
    db.executemany("INSERT INTO chargers VALUES (?,?,?,?,?,?,?,?,?,?,?)", rows)
    db.executemany("INSERT INTO meta VALUES (?,?)", [
        ("kind", "SYNTHETIC test data, invented sites, not for real trips"),
        ("schema", "1"),
        ("created", "2026-11-12"),
    ])
    db.commit()
    db.close()
    print(f"wrote {len(rows)} synthetic chargers to {out}")


if __name__ == "__main__":
    main()
