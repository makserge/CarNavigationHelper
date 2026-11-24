# -*- coding: utf-8 -*-
"""Tests for tools/build_address_db.py with a tiny synthetic OSM file.

Run: python -m pytest tools/tests   (needs pyosmium, same as the builder)
"""
import os
import sqlite3
import sys

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..'))
build_address_db = pytest.importorskip('osmium') and __import__('build_address_db')

# Node ids: places first, POIs, then ways. Coordinates around Munich (48.14, 11.58) and Schwandorf (49.32, 12.11).
OSM = """<?xml version='1.0' encoding='UTF-8'?>
<osm version="0.6" generator="test">
 <node id="1" version="1" lat="48.1374" lon="11.5755"><tag k="place" v="city"/><tag k="name" v="M&#252;nchen"/></node>
 <node id="2" version="1" lat="49.3236" lon="12.1086"><tag k="place" v="town"/><tag k="name" v="Schwandorf"/></node>
 <node id="3" version="1" lat="48.1480" lon="11.5990"><tag k="place" v="suburb"/><tag k="name" v="Bogenhausen"/></node>
 <node id="10" version="1" lat="48.1770" lon="11.5560"><tag k="tourism" v="museum"/><tag k="name" v="BMW Museum"/></node>
 <node id="11" version="1" lat="49.3200" lon="12.1000"><tag k="amenity" v="fuel"/><tag k="brand" v="Aral"/></node>
 <node id="12" version="1" lat="49.3210" lon="12.1010"><tag k="amenity" v="parking"/><tag k="parking" v="multi-storey"/><tag k="operator" v="Stadtwerke"/></node>
 <node id="13" version="1" lat="49.3220" lon="12.1020"><tag k="amenity" v="parking"/></node>
 <node id="14" version="1" lat="49.3230" lon="12.1030"><tag k="amenity" v="parking"/><tag k="name" v="Kundenparkplatz"/><tag k="access" v="private"/></node>
 <node id="15" version="1" lat="49.3240" lon="12.1040"><tag k="amenity" v="restaurant"/><tag k="name" v="Zum Hirschen"/><tag k="addr:street" v="Hauptstra&#223;e"/><tag k="addr:housenumber" v="5"/><tag k="addr:city" v="Neunburg"/></node>
 <node id="16" version="1" lat="49.3250" lon="12.1050"><tag k="amenity" v="cafe"/><tag k="name" v="Caf&#233; Eck"/></node>
 <node id="17" version="1" lat="49.3260" lon="12.1060"><tag k="amenity" v="parking_space"/></node>
 <node id="20" version="1" lat="49.3300" lon="12.1100"/>
 <node id="21" version="1" lat="49.3300" lon="12.1110"/>
 <node id="22" version="1" lat="49.3310" lon="12.1110"/>
 <node id="23" version="1" lat="49.3310" lon="12.1100"/>
 <node id="24" version="1" lat="49.3320" lon="12.1100"/>
 <node id="30" version="1" lat="48.1400" lon="11.5700"/>
 <node id="31" version="1" lat="48.1410" lon="11.5700"/>
 <way id="100" version="1"><nd ref="20"/><nd ref="21"/><nd ref="22"/><nd ref="23"/><nd ref="20"/>
  <tag k="tourism" v="gallery"/><tag k="name" v="Kunsthalle"/></way>
 <way id="101" version="1"><nd ref="20"/><nd ref="21"/><nd ref="22"/><nd ref="23"/><nd ref="20"/>
  <tag k="amenity" v="parking"/><tag k="name" v="Parkhaus Mitte"/></way>
 <way id="102" version="1"><nd ref="30"/><nd ref="31"/><tag k="highway" v="residential"/><tag k="name" v="Lindenweg"/></way>
 <way id="103" version="1"><nd ref="20"/><nd ref="24"/><tag k="highway" v="service"/><tag k="name" v="Nope"/></way>
</osm>
"""


@pytest.fixture(scope='module')
def db(tmp_path_factory):
    d = tmp_path_factory.mktemp('osm')
    src, out = str(d / 'in.osm'), str(d / 'out.sqlite')
    with open(src, 'w', encoding='utf-8') as f:
        f.write(OSM)
    build_address_db.build(src, out, '2026-01-01')
    con = sqlite3.connect(out)
    yield con
    con.close()


def rows(db, name):
    return db.execute("SELECT name, kind, city, importance FROM places WHERE name = ?", (name,)).fetchall()


def fts(db, query):
    match = ' '.join(t + '*' for t in build_address_db.normalize(query).split())
    return [r[0] for r in db.execute(
        "SELECT name FROM places WHERE id IN (SELECT docid FROM places_fts WHERE places_fts MATCH ?)"
        " ORDER BY importance DESC", (match,))]


def test_schema_unchanged(db):
    cols = [r[1] for r in db.execute("PRAGMA table_info(places)")]
    assert cols == ['id', 'name', 'kind', 'street', 'housenumber', 'postcode', 'city', 'lat', 'lon', 'importance']
    assert dict(db.execute("SELECT key, value FROM meta"))['schema_version'] == '1'


def test_museum_has_city_and_high_importance(db):
    assert rows(db, 'BMW Museum') == [('BMW Museum', 'poi', 'München', 60)]
    assert fts(db, 'bmw museum munchen') == ['BMW Museum']   # the app also tries ue spelling


def test_gallery_way_centroid(db):
    assert rows(db, 'Kunsthalle') == [('Kunsthalle', 'poi', 'Schwandorf', 60)]
    assert 'Kunsthalle' in fts(db, 'museum schwandorf')


def test_fuel_name_falls_back_to_brand(db):
    assert rows(db, 'Aral') == [('Aral', 'poi', 'Schwandorf', 30)]
    assert 'Aral' in fts(db, 'aral')
    assert 'Aral' in fts(db, 'tankstelle schwandorf')


def test_parking_rules(db):
    assert rows(db, 'Parkhaus Stadtwerke') == [('Parkhaus Stadtwerke', 'poi', 'Schwandorf', 30)]
    assert rows(db, 'Parkhaus Mitte')[0][3] == 30
    assert 'Parkhaus Mitte' in fts(db, 'parkhaus schwandorf')
    assert rows(db, 'Kundenparkplatz') == []          # private access
    pois = db.execute("SELECT name FROM places WHERE kind='poi'").fetchall()
    assert len(pois) == 7      # unnamed parking and unnamed parking_space without operator are skipped


def test_restaurants_low_importance_and_address_kept(db):
    assert rows(db, 'Zum Hirschen') == [('Zum Hirschen', 'poi', 'Neunburg', 15)]   # addr:city wins
    assert rows(db, 'Café Eck') == [('Café Eck', 'poi', 'Schwandorf', 10)]
    # the address of the restaurant is still an address row
    assert db.execute("SELECT kind FROM places WHERE name = 'Hauptstraße 5'").fetchall() == [('address',)]
    assert 'Zum Hirschen' in fts(db, 'restaurant neunburg')


def test_street_city_and_unwanted_highway(db):
    assert rows(db, 'Lindenweg')[0][2] == 'München'
    assert rows(db, 'Nope') == []


def test_suburb_is_never_a_poi_city(db):
    assert db.execute("SELECT count(*) FROM places WHERE city = 'Bogenhausen'").fetchone()[0] == 0


def test_every_poi_and_address_has_a_city(db):
    assert db.execute("SELECT count(*) FROM places WHERE kind IN ('poi','address') "
                      "AND (city IS NULL OR city = '')").fetchone()[0] == 0


def test_fts_docids_match_ids(db):
    assert db.execute("SELECT count(*) FROM places").fetchone()[0] == db.execute(
        "SELECT count(*) FROM places_fts").fetchone()[0]
