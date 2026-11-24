#!/usr/bin/env python3
"""Convert the Bundesnetzagentur Ladesaeulenregister CSV into the charger SQLite DB.

Usage:  python -I build_charger_db.py INPUT.csv OUTPUT.sqlite
        python -I build_charger_db.py --selftest
Stdlib only. Input is treated as data. Columns are read by header name.
"""
import collections, csv, datetime, io, os, re, sqlite3, sys, unittest

SOURCE = "bnetza-ladesaeulenregister"
KEEP_STATUS = "In Betrieb"
LAT_RANGE, LON_RANGE = (47.0, 55.5), (5.5, 15.5)
ID_COL = "Ladeeinrichtungs-ID"


def num(s):
    s = (s or "").strip().replace(",", ".")
    if not s:
        return None
    try:
        v = float(s)
    except ValueError:
        return None
    return v if v == v and abs(v) != float("inf") else None


def norm_plug(name):
    n = name.strip()
    l = n.lower()
    if "combo" in l or "ccs" in l:
        return "CCS"
    if "chademo" in l:
        return "CHAdeMO"
    if "megawatt" in l or "mcs" in l:
        return "MCS"
    if "typ 2" in l or "type 2" in l:
        return "Type2"
    if "typ 1" in l or "type 1" in l:
        return "Type1"
    if "schuko" in l:
        return "Schuko"
    if "cee" in l:
        return "CEE"
    return re.sub(r"\s+", "", re.sub(r"^(AC|DC)\s+", "", n))[:12] or "Other"


def fmt_kw(v):
    return str(int(v)) if float(v).is_integer() else ("%.1f" % v).rstrip("0").rstrip(".")


def parse_date(text):
    m = re.search(r"Letzte Aktualisierung[^0-9]*(\d{2})\.(\d{2})\.(\d{4})", text)
    return "%s-%s-%s" % (m.group(3), m.group(2), m.group(1)) if m else None


def convert_rows(lines):
    """Yield ('meta', updated_iso) first, then ('status', s), ('skip', reason), ('row', dict)."""
    reader = csv.reader(lines, delimiter=";")
    updated, header = None, None
    for row in reader:
        if row and row[0].strip().lstrip("﻿") == ID_COL:
            header = [c.strip() for c in row]
            break
        updated = updated or parse_date(";".join(row))
    if header is None:
        raise SystemExit("header row not found")
    ix = {n: i for i, n in enumerate(header)}
    need = [ID_COL, "Betreiber", "Status", "Breitengrad", "Längengrad", "Nennleistung Ladeeinrichtung [kW]"]
    missing = [c for c in need if c not in ix]
    if missing:
        raise SystemExit("missing columns: %s" % missing)
    last_needed = max(ix[c] for c in need)
    yield ("meta", updated)

    def get(row, name):
        i = ix.get(name)
        return row[i].strip() if i is not None and i < len(row) else ""

    for row in reader:
        if not row or not any(c.strip() for c in row):
            continue
        if len(row) <= last_needed:
            yield ("skip", "broken_row")
            continue
        status = get(row, "Status")
        yield ("status", status)
        if status != KEEP_STATUS:
            yield ("skip", "status_not_in_betrieb")
            continue
        cid = get(row, ID_COL)
        if not cid:
            yield ("skip", "no_id")
            continue
        lat_s, lon_s = get(row, "Breitengrad"), get(row, "Längengrad")
        if not lat_s or not lon_s:
            yield ("skip", "no_coordinates")
            continue
        lat, lon = num(lat_s), num(lon_s)
        if lat is None or lon is None:
            yield ("skip", "bad_coordinates")
            continue
        if not (LAT_RANGE[0] <= lat <= LAT_RANGE[1] and LON_RANGE[0] <= lon <= LON_RANGE[1]):
            yield ("skip", "coordinates_outside_germany")
            continue
        station_kw = num(get(row, "Nennleistung Ladeeinrichtung [kW]"))
        conn = collections.OrderedDict()
        plug_kws = []
        for k in range(1, 7):
            types = get(row, "Steckertypen%d" % k)
            kw = num(get(row, "Nennleistung Stecker%d" % k))
            if kw is not None:
                plug_kws.append(kw)
            for t in types.split(";"):
                if t.strip():
                    p = norm_plug(t)
                    prev = conn.get(p)
                    if p not in conn or (kw is not None and (prev is None or prev < kw)):
                        conn[p] = kw if kw is not None else prev
        max_kw = max(plug_kws) if plug_kws else station_kw
        if max_kw is None or max_kw <= 0:
            yield ("skip", "no_power")
            continue
        connectors = ";".join(
            "%s:%s" % (p, fmt_kw(kw)) if kw is not None else p for p, kw in conn.items())
        pts = num(get(row, "Anzahl Ladepunkte"))
        yield ("row", dict(
            id=cid,
            name=get(row, "Anzeigename (Karte)") or get(row, "Betreiber"),
            operator=get(row, "Betreiber"),
            lat=lat, lon=lon, max_kw=max_kw,
            points=int(pts) if pts is not None else len(conn),
            connectors=connectors))


def build(lines, db_path):
    if os.path.exists(db_path):
        os.remove(db_path)
    con = sqlite3.connect(db_path)
    con.executescript(
        "CREATE TABLE chargers(id TEXT PRIMARY KEY, name TEXT, operator TEXT, lat REAL, lon REAL,"
        " max_kw REAL, points INTEGER, connectors TEXT, source TEXT, updated TEXT);"
        "CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT);")
    skips, statuses, seen, batch = collections.Counter(), collections.Counter(), set(), []
    stream = convert_rows(lines)
    updated = next(stream)[1] or datetime.date.today().isoformat()
    for ev in stream:
        if ev[0] == "status":
            statuses[ev[1]] += 1
        elif ev[0] == "skip":
            skips[ev[1]] += 1
        elif ev[0] == "row":
            d = ev[1]
            if d["id"] in seen:
                skips["duplicate_id"] += 1
                continue
            seen.add(d["id"])
            batch.append((d["id"], d["name"], d["operator"], d["lat"], d["lon"], d["max_kw"],
                          d["points"], d["connectors"], SOURCE, updated))
    n = len(batch)
    con.executemany("INSERT INTO chargers VALUES(?,?,?,?,?,?,?,?,?,?)", batch)
    con.execute("CREATE INDEX idx_chargers_lat ON chargers(lat)")
    con.execute("CREATE INDEX idx_chargers_lon ON chargers(lon)")
    built = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    meta = [("schema_version", "1"), ("source", SOURCE), ("licence", "CC BY 4.0"),
            ("attribution", "Bundesnetzagentur.de"), ("built_at", built),
            ("row_count", str(n)), ("source_updated", updated)]
    meta += [("skipped_" + k, str(v)) for k, v in sorted(skips.items())]
    con.executemany("INSERT INTO meta VALUES(?,?)", meta)
    con.commit()
    con.close()
    return n, skips, statuses


SAMPLE = (
    "Ladesäulenregister Bundesnetzagentur;;;\n"
    "Letzte Aktualisierung vom: 01.09.2026;;;\n"
    "Allgemeine Informationen;;;\n"
    "Ladeeinrichtungs-ID;Betreiber;Anzeigename (Karte);Status;Art der Ladeeinrichtung;"
    "Anzahl Ladepunkte;Nennleistung Ladeeinrichtung [kW];Breitengrad;Längengrad;"
    "Steckertypen1;Nennleistung Stecker1;Steckertypen2;Nennleistung Stecker2\n"
    "1;OpA;A;In Betrieb;Normal;2;22;48,5;12,1;AC Typ 2 Steckdose;22;AC Typ 2 Steckdose;22\n"
    "2;OpB;B;In Betrieb;Schnell;2;150;49,123456;11,5;"
    "DC Fahrzeugkupplung Typ Combo 2 (CCS);150;AC Typ 2 Steckdose;22\n"
    "3;OpC;C;In Betrieb;Normal;1;11;;;AC Typ 2 Steckdose;11;;\n"
    "4;OpD;D;In Wartung;Normal;1;11;50,1;10,1;AC Typ 2 Steckdose;11;;\n"
    "5;OpE;E;In Betrieb;Normal;1;11;10,0;10,1;AC Typ 2 Steckdose;11;;\n"
    "6;OpF;F;In Betrieb;Normal;1;50;50,1,2;10,1;DC CHAdeMO;50;;\n"
    "7;OpG;G;In Betrieb;Normal;1;;50,1;10,1;AC Typ 2 Steckdose;;;\n"
    "8;broken\n"
)


class SelfTest(unittest.TestCase):
    def test_all(self):
        import tempfile
        p = os.path.join(tempfile.mkdtemp(), "t.sqlite")
        n, skips, statuses = build(io.StringIO(SAMPLE), p)
        self.assertEqual(n, 2)
        for k in ("no_coordinates", "status_not_in_betrieb", "coordinates_outside_germany",
                  "bad_coordinates", "no_power", "broken_row"):
            self.assertEqual(skips[k], 1, k)
        con = sqlite3.connect(p)
        r = {x[0]: x for x in con.execute("SELECT * FROM chargers")}
        self.assertEqual(r["1"][3:5], (48.5, 12.1))  # decimal comma
        self.assertEqual(r["1"][7], "Type2:22")
        self.assertEqual(r["2"][7], "CCS:150;Type2:22")
        self.assertEqual(r["2"][5], 150.0)
        self.assertEqual(r["2"][3], 49.123456)
        self.assertEqual(r["2"][8], SOURCE)
        self.assertEqual(r["2"][9], "2026-09-01")
        m = dict(con.execute("SELECT key,value FROM meta"))
        self.assertEqual(m["row_count"], "2")
        self.assertEqual(m["licence"], "CC BY 4.0")
        self.assertEqual(m["schema_version"], "1")
        idx = {x[1] for x in con.execute("PRAGMA index_list(chargers)")}
        self.assertTrue({"idx_chargers_lat", "idx_chargers_lon"} <= idx)
        self.assertEqual(norm_plug("AC Typ 2 Fahrzeugkupplung"), "Type2")
        self.assertEqual(norm_plug("DC CHAdeMO"), "CHAdeMO")
        con.close()


def main(argv):
    if argv[:1] == ["--selftest"]:
        suite = unittest.defaultTestLoader.loadTestsFromTestCase(SelfTest)
        return 0 if unittest.TextTestRunner(verbosity=2).run(suite).wasSuccessful() else 1
    if len(argv) != 2:
        print(__doc__)
        return 2
    with open(argv[0], encoding="utf-8-sig", newline="") as f:
        n, skips, statuses = build(f, argv[1])
    print("kept", n)
    print("skipped", dict(skips))
    print("status values", dict(statuses))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
