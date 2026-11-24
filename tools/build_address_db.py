#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""Build an offline address/place search SQLite DB from an OSM PBF (pyosmium).

Usage: build_address_db.py INPUT.osm.pbf OUTPUT.sqlite [BUILT_AT_DATE]

Kinds: address, street, place, poi. POIs: museum/gallery, fuel, parking, restaurant/cafe/fast_food
/biergarten, hotel, hospital, pharmacy, charging_station (see poi_info()); rows without addr:city get the
nearest city/town/village as city.

normalize(text) -- THE shared contract with the Android app:
  1. lowercase
  2. 'ß'->'ss', 'ä'->'a', 'ö'->'o', 'ü'->'u'
  3. any whitespace-delimited token ending in 'str.' or 'str' gets that ending
     replaced by 'strasse' (hauptstr. -> hauptstrasse). 'straße'/'strasse' are
     otherwise NOT collapsed/altered.
  4. every char that is not a letter or digit becomes a space
  5. collapse runs of spaces, strip
FTS text = normalize(name + " " + city + " " + postcode); the app must apply
the same normalize() to the query and append '*' to each prefix term.
"""
import os
import re
import sqlite3
import sys
import time
from datetime import date

import osmium

_STR_RE = re.compile(r'str\.?(?=\s|$)')


def normalize(text):
    s = (text or '').lower()
    s = s.replace('ß', 'ss').replace('ä', 'a').replace('ö', 'o').replace('ü', 'u')
    s = _STR_RE.sub('strasse', s)
    s = ''.join(c if c.isalnum() else ' ' for c in s)
    return ' '.join(s.split())


SCHEMA = """
CREATE TABLE places(id INTEGER PRIMARY KEY, name TEXT, kind TEXT, street TEXT, housenumber TEXT, postcode TEXT, city TEXT, lat REAL, lon REAL, importance INTEGER);
CREATE VIRTUAL TABLE places_fts USING fts4(text, tokenize=unicode61, prefix="2,3,4");
CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT);
"""
PLACE_IMP = {'city': 100, 'town': 80, 'village': 60, 'suburb': 40, 'hamlet': 40, 'municipality': 60}
STREET_HW = {'residential', 'living_street', 'unclassified', 'tertiary', 'secondary',
             'primary', 'trunk', 'motorway'}
# Generic POIs (kind 'poi', importance 20, FTS text = name + city + postcode)
POI_AMENITY = {'charging_station', 'hospital', 'pharmacy'}
GENERIC_POI_IMP = 20
# Category POIs: (importance, extra FTS keywords). Keywords are only indexed (FTS), never stored, so
# 'museum regensburg' also finds 'Haus der Bayerischen Geschichte' and 'tankstelle x' finds 'Aral'.
RESTAURANT_AMENITY = {'restaurant': (15, 'restaurant'), 'cafe': (10, 'cafe'),
                      'fast_food': (10, 'imbiss fast food'), 'biergarten': (10, 'biergarten')}
TOURISM_MUSEUM = {'museum': (60, 'museum'), 'gallery': (60, 'galerie museum')}
FUEL_IMP = 30
PARKING_GARAGE_IMP = 30      # parkhaus / tiefgarage
PARKING_IMP = 20             # named surface car park
PARKING_BLOCKED_ACCESS = {'private', 'no', 'customers', 'permit', 'delivery'}
GARAGE_TYPES = {'multi-storey', 'underground', 'garage', 'garages'}
# Settlements that can be the 'city' of a POI/address (hamlets and suburbs are too small / are districts)
CITY_WEIGHT = {'city': 3.0, 'town': 2.0, 'municipality': 1.5, 'village': 1.0}
GRID = 0.1


def _first(tags, *keys):
    for k in keys:
        v = (tags.get(k) or '').strip()
        if v:
            return v
    return ''


def poi_info(tags):
    """Classify a tag set as a POI. Returns (name, importance, extra_fts_text) or None.

    kind is always 'poi' (the schema and the app know no other POI kind)."""
    amenity, tourism = tags.get('amenity'), tags.get('tourism')
    name = (tags.get('name') or '').strip()
    if tourism in TOURISM_MUSEUM:
        if not name:
            return None
        imp, kw = TOURISM_MUSEUM[tourism]
        return name, imp, kw
    if amenity == 'fuel':
        brand = _first(tags, 'brand', 'operator')
        name = name or brand
        if not name:
            return None
        extra = 'tankstelle'
        if brand and normalize(brand) not in normalize(name):
            extra += ' ' + brand
        return name, FUEL_IMP, extra
    if amenity in ('parking', 'parking_space'):
        if tags.get('access') in PARKING_BLOCKED_ACCESS:
            return None
        nn = normalize(name)
        garage = tags.get('parking') in GARAGE_TYPES or 'parkhaus' in nn or 'tiefgarage' in nn
        if amenity == 'parking_space' and not name:
            return None
        if not name:
            op = _first(tags, 'operator', 'brand')
            if not op:
                return None
            name = ('Parkhaus ' if garage else 'Parkplatz ') + op
        kw = 'parkhaus tiefgarage parkplatz' if garage else 'parkplatz'
        return name, PARKING_GARAGE_IMP if garage else PARKING_IMP, kw
    if not name:
        return None
    if amenity in RESTAURANT_AMENITY:
        imp, kw = RESTAURANT_AMENITY[amenity]
        return name, imp, kw
    if amenity in POI_AMENITY or tourism == 'hotel':
        return name, GENERIC_POI_IMP, ''
    return None


class Handler(osmium.SimpleHandler):
    def __init__(self, db):
        super().__init__()
        self.db = db
        self.cur = db.cursor()
        self.nid = 0
        self.grid = {}          # (gx,gy) -> [(lat,lon,name)] place nodes for nearest lookup (streets)
        self.cgrid = {}         # (gx,gy) -> [(lat,lon,name,weight)] city/town/village/municipality (POI/address city)
        self.streets = set()    # (street, city)
        self.counts = {'address': 0, 'street': 0, 'place': 0, 'poi': 0}
        self.pending = []       # rows without a city seen in the node pass, filled once all place nodes are known
        self.nodes_done = False

    def add(self, name, kind, street, hn, pc, city, lat, lon, imp, extra=''):
        if not city and kind in ('address', 'poi'):
            if not self.nodes_done:
                # place nodes may come later in the node pass: resolve the city in flush_pending()
                self.pending.append((name, kind, street, hn, pc, lat, lon, imp, extra))
                return
            city = self.city_of(lat, lon)
        self.nid += 1
        self.counts[kind] += 1
        self.cur.execute("INSERT INTO places VALUES(?,?,?,?,?,?,?,?,?,?)",
                         (self.nid, name, kind, street, hn, pc, city, lat, lon, imp))
        self.cur.execute("INSERT INTO places_fts(docid,text) VALUES(?,?)",
                         (self.nid, normalize('%s %s %s %s' % (name, city or '', pc or '', extra))))
        if self.nid % 200000 == 0:
            self.db.commit()

    def flush_pending(self):
        self.nodes_done = True
        pend, self.pending = self.pending, []
        for name, kind, street, hn, pc, lat, lon, imp, extra in pend:
            self.add(name, kind, street, hn, pc, '', lat, lon, imp, extra)

    def city_of(self, lat, lon):
        """Municipality-ish name: nearest city/town/village, big places win over closer small ones."""
        gx, gy = int(lat / GRID), int(lon / GRID)
        best, bd = '', 1e18
        for r in (1, 2, 4):
            for x in range(gx - r, gx + r + 1):
                for y in range(gy - r, gy + r + 1):
                    for plat, plon, nm, w in self.cgrid.get((x, y), ()):
                        d = ((plat - lat) ** 2 + ((plon - lon) * 0.65) ** 2) / (w * w)
                        if d < bd:
                            bd, best = d, nm
            if best:
                break
        return best

    def nearest(self, lat, lon):
        gx, gy = int(lat / GRID), int(lon / GRID)
        best, bd = '', 1e9
        for r in (1, 2, 4):
            for x in range(gx - r, gx + r + 1):
                for y in range(gy - r, gy + r + 1):
                    for plat, plon, nm in self.grid.get((x, y), ()):
                        d = (plat - lat) ** 2 + ((plon - lon) * 0.65) ** 2
                        if d < bd:
                            bd, best = d, nm
            if best:
                break
        return best

    def handle_tags(self, tags, lat, lon, is_way):
        hn = tags.get('addr:housenumber')
        st = tags.get('addr:street')
        poi = poi_info(tags)
        if poi:
            # a POI with an address also stays searchable as an address row
            pname, imp, extra = poi
            self.add(pname, 'poi', '', '', tags.get('addr:postcode', ''), tags.get('addr:city', ''),
                     lat, lon, imp, extra)
        if hn and st:
            self.add('%s %s' % (st, hn), 'address', st, hn, tags.get('addr:postcode', ''),
                     tags.get('addr:city', ''), lat, lon, 10)
            return
        name = tags.get('name')
        if not name:
            return
        if is_way:
            if tags.get('highway') in STREET_HW:
                city = self.nearest(lat, lon)
                key = (name, city)
                if key not in self.streets:
                    self.streets.add(key)
                    self.add(name, 'street', name, '', '', city, lat, lon, 30)
        else:
            pl = tags.get('place')
            if pl in PLACE_IMP:
                self.add(name, 'place', '', '', '', '', lat, lon, PLACE_IMP[pl])
                if pl != 'suburb':
                    self.grid.setdefault((int(lat / GRID), int(lon / GRID)), []).append((lat, lon, name))
                if pl in CITY_WEIGHT:
                    self.cgrid.setdefault((int(lat / GRID), int(lon / GRID)), []).append(
                        (lat, lon, name, CITY_WEIGHT[pl]))

    def node(self, n):
        if not n.tags or not n.location.valid():
            return
        self.handle_tags(n.tags, n.location.lat, n.location.lon, False)

    def way(self, w):
        if not self.nodes_done:
            self.flush_pending()     # all nodes (incl. every place node) have been seen
        t = w.tags
        if not (('addr:housenumber' in t and 'addr:street' in t) or
                ('name' in t and t.get('highway') in STREET_HW) or poi_info(t)):
            return
        sl = so = 0.0
        c = 0
        for nd in w.nodes:
            loc = nd.location
            if loc.valid():
                sl += loc.lat
                so += loc.lon
                c += 1
        if c:
            self.handle_tags(t, sl / c, so / c, True)


def build(src, out, built=None):
    built = built or date.today().isoformat()
    t0 = time.time()
    if os.path.exists(out):
        os.remove(out)
    db = sqlite3.connect(out)
    db.executescript(SCHEMA)
    h = Handler(db)
    h.apply_file(src, locations=True, idx='flex_mem')
    h.flush_pending()        # files without ways
    db.commit()
    total = sum(h.counts.values())
    db.executemany("INSERT INTO meta VALUES(?,?)", [
        ('schema_version', '1'), ('source', os.path.basename(src)),
        ('built_at', built), ('count', str(total))])
    db.commit()
    db.execute("INSERT INTO places_fts(places_fts) VALUES('optimize')")
    db.commit()
    db.execute("VACUUM")
    db.close()
    print('counts', h.counts, 'total', total)
    print('size MB %.1f' % (os.path.getsize(out) / 1e6), 'time %.0fs' % (time.time() - t0))
    return h.counts


def main():
    build(sys.argv[1], sys.argv[2], sys.argv[3] if len(sys.argv) > 3 else None)


if __name__ == '__main__':
    main()
