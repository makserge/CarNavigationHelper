# Address DB contract (schema_version=1)

Built by `tools/build_address_db.py` from an OSM PBF.

```sql
CREATE TABLE places(id INTEGER PRIMARY KEY, name TEXT, kind TEXT, street TEXT, housenumber TEXT, postcode TEXT, city TEXT, lat REAL, lon REAL, importance INTEGER);
CREATE VIRTUAL TABLE places_fts USING fts4(text, tokenize=unicode61, prefix="2,3,4");  -- docid = places.id
CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT);  -- schema_version, source, built_at, count
```

kind: `address` (importance 10), `street` (30), `place` (city 100, town 80, village 60, suburb/hamlet 40), `poi` (see below).
Address name = "<street> <housenumber>". Street city = nearest place node (any place except suburb).

## POI rows (kind `poi`; no schema change, same columns as every other kind)
Nodes and ways (way = centroid of its nodes). Relations (multipolygon museums etc.) are NOT extracted.
| Category | OSM tags | name | importance | extra FTS words |
|---|---|---|---|---|
| Museum, gallery | `tourism=museum\|gallery` (name required) | name | 60 | `museum` (gallery: `galerie museum`) |
| Fuel | `amenity=fuel` | name, else brand, else operator | 30 | `tankstelle` (+ brand when not in the name) |
| Parking garage | `amenity=parking` with `parking=multi-storey\|underground\|garage(s)` or "Parkhaus"/"Tiefgarage" in the name | name, else "Parkhaus " + operator/brand | 30 | `parkhaus tiefgarage parkplatz` |
| Parking | other `amenity=parking`, `amenity=parking_space` only with a name | name, else "Parkplatz " + operator/brand (not for parking_space) | 20 | `parkplatz` |
| Restaurant | `amenity=restaurant` | name | 15 | `restaurant` |
| Cafe, fast food, beer garden | `amenity=cafe\|fast_food\|biergarten` | name | 10 | `cafe` / `imbiss fast food` / `biergarten` |
| Other | `amenity=charging_station\|hospital\|pharmacy`, `tourism=hotel` (name required) | name | 20 | none |

Parking with `access=private|no|customers|permit|delivery` and unnamed parking without operator are skipped.
The extra words are only indexed in `places_fts` (so "museum regensburg", "tankstelle schwandorf", "parkhaus ..." match);
they are not stored in `places`. A POI that also has addr:street + addr:housenumber additionally gets its own `address` row.

## City of POI, address and street rows
`addr:city` if the object has it; otherwise the nearest settlement node (`place=city|town|municipality|village`, distance
divided by a weight 3 / 2 / 1.5 / 1, so a big city beats a closer small village; suburbs and hamlets never). Rows seen in the
node pass are resolved after all place nodes are known. This is a nearest-place heuristic, not a point-in-polygon of
administrative boundaries: at municipality borders the neighbour village can win. `place` rows keep an empty city.

## normalize() (apply to indexed text AND to the user query)
1. lowercase
2. ß->ss, ä->a, ö->o, ü->u
3. a whitespace-delimited token ending in `str.` or `str` -> ending replaced by `strasse` (hauptstr. -> hauptstrasse); `straße`/`strasse` otherwise unchanged
4. every non-letter/digit char -> space
5. collapse spaces

FTS text = normalize(name + " " + city + " " + postcode).
Query: normalize, split into tokens, `MATCH 'tok1* tok2* ...'` (FTS4 implicit AND), join places on docid = id, order by importance DESC.

## Tests
`python -m pytest tools/tests` (needs pyosmium; uses a tiny synthetic OSM XML: museum, gallery way, fuel by brand, parking
rules, restaurant with address, city fill, FTS queries).
