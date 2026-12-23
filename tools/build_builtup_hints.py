#!/usr/bin/env python3
"""Built-up (inside a village or town) speed hints from the town signs: 50 km/h on through roads without a limit in the map.

The map tiles only carry numeric maxspeed tags, and most roads inside villages have none: the limit is the legal default
inside a closed settlement, between the town signs (50 km/h in all ten countries of the maps: DE AT PL IT HR SI HU RS BA ME;
Poland's 60 km/h at night is not used). OSM maps the signs as points (traffic_sign=city_limit, DE:310 / DE:311, mostly
without a direction, with the place name) but not the built-up area itself.

Method, per country:
  1. Through roads (primary, secondary, tertiary, unclassified, links) with no speed tag of their own are joined into
     chains: ways that meet end to end at a point where only those two ways meet and that have the same ref.
  2. Every sign is snapped to the chains within SIGN_SNAP_M. The positions along a chain split it into intervals.
  3. An interval is built-up when settlement land use (landuse=residential/commercial/retail polygons within EVIDENCE_M,
     place nodes within PLACE_M) lies along most of it: between two signs at least 50 %, between a chain end and a sign at
     least 70 %. The stretch from the exit sign of one village to the entry sign of the next has none and stays free.
  4. A chain without any sign (not mapped) falls back to residential land use on BOTH sides of the road for at least
     FALLBACK_MIN_RUN_M (a bypass along the edge of an estate has houses on one side only).
Residential streets are left out: untagged ones are often 30 zones and a too high limit is worse than none. A road with
any maxspeed tag, a zone / type tag (build_speed_hints.py's) or motorroad=yes is skipped. The app lays hints only into
stretches without a tagged limit, so a tagged limit (70 through a village, a 30 zone) always wins.

Input (GeoJSON sequences made with osmium, see signs_extract.sh / builtup_extract.sh): areas (polygons of landuse and
place), roads (linestrings), signs (points), place points. Needs shapely >= 2.0 and numpy.
"""
import argparse
import json
import math
import sys

BUILT_UP_KMH = 50
ROAD_CLASSES = {"primary", "secondary", "tertiary", "unclassified",
                "primary_link", "secondary_link", "tertiary_link"}
ZONE_KEYS = ("maxspeed:type", "source:maxspeed", "zone:maxspeed", "zone:traffic",
             "maxspeed:type:forward", "maxspeed:type:backward")
LAND_USES = {"residential", "commercial", "retail"}
STEP_M = 40.0               # sample spacing along a chain
SIGN_SNAP_M = 25.0          # a sign counts for a chain when it is this close to it
SIGN_MERGE_M = 100.0        # signs of the two directions / of a double sign at one place
EVIDENCE_M = 40.0           # settlement land use this close to the road point is evidence
PLACE_M = 250.0             # a place node (village, hamlet) this close is evidence
SIDE_OFFSET_M = 20.0        # fallback: look left and right of the road
SIDE_REACH_M = 20.0
INTERIOR_MAX_M = 8000.0
END_MAX_M = 4000.0
INTERIOR_FRAC = 0.5
END_FRAC = 0.7
MIN_INTERVAL_M = 100.0
FALLBACK_BRIDGE_M = 80.0
FALLBACK_MIN_RUN_M = 300.0
R = 6371008.8
LON0 = 10.5                 # central meridian of the sinusoidal projection (middle of the maps): metric within ~1 %


def project(lon, lat):
    la = math.radians(lat)
    return R * math.radians(lon - LON0) * math.cos(la), R * la


def unproject(x, y):
    lat = math.degrees(y / R)
    c = math.cos(math.radians(lat))
    return LON0 + (math.degrees(x / (R * c)) if c > 1e-9 else 0.0), lat


def road_wanted(props):
    """True for a through road without any speed information of its own."""
    if props.get("highway") not in ROAD_CLASSES:
        return False
    if props.get("motorroad") == "yes" or props.get("area") == "yes":
        return False
    for k in props:
        if k == "maxspeed" or k.startswith("maxspeed:") or k in ZONE_KEYS:
            return False
    return True


# ------------------------------------------------------------------------------------------------ chains
def _key(pt):
    return round(pt[0] * 1e7), round(pt[1] * 1e7)


def build_chains(ways):
    """ways: [(ref, [(lon, lat), ...]), ...]. Returns chains [(ref, [(lon, lat), ...])]: ways that meet end to end where
    exactly those two ways end, with the same ref, joined. Closed ways stay alone."""
    ends = {}
    for i, (ref, pts) in enumerate(ways):
        if len(pts) < 2 or _key(pts[0]) == _key(pts[-1]):
            continue
        ends.setdefault(_key(pts[0]), []).append((i, 0))
        ends.setdefault(_key(pts[-1]), []).append((i, 1))
    nxt = {}  # (way, end) -> (way2, end2)
    for lst in ends.values():
        if len(lst) == 2 and lst[0][0] != lst[1][0] and ways[lst[0][0]][0] == ways[lst[1][0]][0]:
            nxt[lst[0]] = lst[1]
            nxt[lst[1]] = lst[0]
    seen = set()
    out = []

    def walk(start, entry_end):
        coords = []
        w, e = start, entry_end
        while True:
            seen.add(w)
            pts = ways[w][1]
            seg = pts if e == 0 else pts[::-1]
            coords.extend(seg if not coords else seg[1:])
            nb = nxt.get((w, 1 - e))
            if nb is None or nb[0] in seen:
                return coords
            w, e = nb

    for i, (ref, pts) in enumerate(ways):
        if i in seen or len(pts) < 2:
            continue
        if _key(pts[0]) == _key(pts[-1]):
            seen.add(i)
            out.append((ref, list(pts)))
            continue
        for e in (0, 1):
            if (i, e) not in nxt:  # a chain end: walk from here
                out.append((ref, walk(i, e)))
                break
    for i, (ref, pts) in enumerate(ways):  # rings of ways with no free end
        if i not in seen and len(pts) >= 2:
            out.append((ref, walk(i, 0)))
    return out


def densify(pts, step=STEP_M):
    """pts: [(x, y)] in meters. Points every <= step along the line, the vertices kept. Returns (points, along)."""
    out = [pts[0]]
    along = [0.0]
    d = 0.0
    for (x0, y0), (x1, y1) in zip(pts, pts[1:]):
        seg = math.hypot(x1 - x0, y1 - y0)
        if seg <= 0.0:
            continue
        n = max(1, int(math.ceil(seg / step)))
        for i in range(1, n + 1):
            t = i / n
            out.append((x0 + (x1 - x0) * t, y0 + (y1 - y0) * t))
            along.append(d + seg * t)
        d += seg
    return out, along


# ------------------------------------------------------------------------------------------------ decisions
def runs(flags, along, bridge=FALLBACK_BRIDGE_M, min_run=FALLBACK_MIN_RUN_M):
    """Index ranges (i, j) inclusive of flagged stretches: gaps up to bridge meters joined, at least min_run meters long."""
    spans = []
    i = last = None
    for k, f in enumerate(flags):
        if f:
            if i is None:
                i = k
            last = k
        elif i is not None and along[k] - along[last] > bridge:
            spans.append((i, last))
            i = None
    if i is not None:
        spans.append((i, last))
    merged = []
    for s in spans:
        if merged and along[s[0]] - along[merged[-1][1]] <= bridge:
            merged[-1] = (merged[-1][0], s[1])
        else:
            merged.append(s)
    return [(a, b) for a, b in merged if along[b] - along[a] >= min_run]


def merge_positions(positions, gap=SIGN_MERGE_M):
    """Sorted sign positions along a chain, those closer than gap joined (mean)."""
    out = []
    for p in sorted(positions):
        if out and p - out[-1][-1] <= gap:
            out[-1].append(p)
        else:
            out.append([p])
    return [sum(g) / len(g) for g in out]


def decide_with_signs(along, near, bounds):
    """Index ranges (i, j) of the built-up intervals of a chain split at the sign positions [bounds] (meters along)."""
    n = len(along)
    if n < 2:
        return []
    cuts = [0.0] + [b for b in bounds if 0.0 < b < along[-1]] + [along[-1]]
    found = []
    for k in range(len(cuts) - 1):
        a, b = cuts[k], cuts[k + 1]
        length = b - a
        if length < MIN_INTERVAL_M:
            continue
        idx = [i for i in range(n) if a <= along[i] <= b]
        if not idx:
            continue
        frac = sum(1 for i in idx if near[i]) / len(idx)
        interior = 0 < k < len(cuts) - 2
        if (interior and length <= INTERIOR_MAX_M and frac >= INTERIOR_FRAC) or \
           (not interior and length <= END_MAX_M and frac >= END_FRAC):
            found.append((idx[0], idx[-1]))
    merged = []
    for s in found:
        if merged and s[0] <= merged[-1][1] + 1:
            merged[-1] = (merged[-1][0], s[1])
        else:
            merged.append(s)
    return merged


# ------------------------------------------------------------------------------------------------ io
def _read_gjs(path):
    with open(path, encoding="utf-8") as f:
        for line in f:
            line = line.strip("\x1e\r\n ")
            if line:
                try:
                    yield json.loads(line)
                except ValueError:
                    continue


def _proj_coords(c):
    import numpy as np
    la = np.radians(c[:, 1])
    out = np.empty_like(c)
    out[:, 0] = R * np.radians(c[:, 0] - LON0) * np.cos(la)
    out[:, 1] = R * la
    return out


def load_areas(path):
    """(residential_polygons, any_settlement_polygons), projected shapely geometries. Only landuse polygons count; place
    areas (often whole municipalities) and boundary relations are left out."""
    import numpy as np
    import shapely
    from shapely.geometry import shape
    res, other = [], []
    for feat in _read_gjs(path):
        props = feat.get("properties") or {}
        g = feat.get("geometry")
        lu = props.get("landuse")
        if lu not in LAND_USES or not g or g.get("type") not in ("Polygon", "MultiPolygon"):
            continue
        if props.get("boundary") or props.get("type") == "boundary":
            continue
        try:
            geom = shape(g)
        except Exception:
            continue
        if geom.is_empty:
            continue
        (res if lu == "residential" else other).append(geom)
    out = []
    for lst in (res, other):
        out.append(list(shapely.transform(np.array(lst, dtype=object), _proj_coords)) if lst else [])
    return out[0], out[0] + out[1]


def load_points(path):
    import numpy as np
    pts = []
    for feat in _read_gjs(path):
        g = feat.get("geometry") or {}
        if g.get("type") == "Point":
            pts.append(project(*g["coordinates"][:2]))
    return np.array(pts, dtype=float).reshape(-1, 2)


def _hits(tree, xy, distance):
    """Boolean per point of xy (N, 2): a geometry of tree within distance meters."""
    import numpy as np
    import shapely
    out = np.zeros(len(xy), dtype=bool)
    if tree is None or len(xy) == 0:
        return out
    idx = tree.query(shapely.points(xy), predicate="dwithin", distance=distance)
    out[idx[0]] = True
    return out


def iter_builtup_hints(areas_gjs, roads_gjs, signs_gjs, places_gjs=None, log=None):
    """Yields (kmh, [(lon, lat), ...], source) for every built-up stretch of an untagged through road."""
    import numpy as np
    import shapely
    from shapely.strtree import STRtree
    res, anyp = load_areas(areas_gjs)
    signs = load_points(signs_gjs)
    places = load_points(places_gjs) if places_gjs else np.zeros((0, 2))
    if log:
        log("residential %d, settlement %d, signs %d, places %d" % (len(res), len(anyp), len(signs), len(places)))
    t_res = STRtree(res) if res else None
    t_any = STRtree(anyp) if anyp else None
    t_sign = STRtree(shapely.points(signs)) if len(signs) else None
    t_place = STRtree(shapely.points(places)) if len(places) else None

    ways = []
    for feat in _read_gjs(roads_gjs):
        props = feat.get("properties") or {}
        g = feat.get("geometry") or {}
        if g.get("type") == "LineString" and len(g.get("coordinates", [])) >= 2 and road_wanted(props):
            ways.append((props.get("ref") or "", [(c[0], c[1]) for c in g["coordinates"]]))
    chains = build_chains(ways)
    del ways
    if log:
        log("chains %d" % len(chains))

    n_hints = 0
    BATCH = 4000
    for b0 in range(0, len(chains), BATCH):
        part = chains[b0:b0 + BATCH]
        dens = []
        for _, pts in part:
            d, al = densify([project(lon, lat) for lon, lat in pts])
            dens.append((np.array(d), np.array(al)))
        allxy = np.concatenate([d for d, _ in dens])
        offs = np.cumsum([0] + [len(d) for d, _ in dens])
        near = _hits(t_any, allxy, EVIDENCE_M) | _hits(t_place, allxy, PLACE_M)
        # signs: for each sign the nearest sampled point within SIGN_SNAP_M (per chain), as a position along the chain
        sign_pos = [[] for _ in part]
        if t_sign is not None:
            pairs = t_sign.query(shapely.points(allxy), predicate="dwithin", distance=SIGN_SNAP_M)
            if pairs.shape[1]:
                pi, si = pairs
                chain_of = np.searchsorted(offs, pi, side="right") - 1
                d2 = np.hypot(allxy[pi, 0] - signs[si, 0], allxy[pi, 1] - signs[si, 1])
                best = {}
                for p, s, c, dd in zip(pi.tolist(), si.tolist(), chain_of.tolist(), d2.tolist()):
                    k = (c, s)
                    if k not in best or dd < best[k][0]:
                        best[k] = (dd, p)
                for (c, _), (_, p) in best.items():
                    sign_pos[c].append(float(dens[c][1][p - offs[c]]))
        for c, (ref, pts) in enumerate(part):
            xy, al = dens[c]
            lo, hi = offs[c], offs[c + 1]
            if len(xy) < 2:
                continue
            if sign_pos[c]:
                spans = decide_with_signs(al, near[lo:hi], merge_positions(sign_pos[c]))
                src = "sign"
            else:
                spans = []
                src = "area"
                resnear = _hits(t_res, xy, EVIDENCE_M)
                if resnear.any() and al[-1] >= FALLBACK_MIN_RUN_M:
                    d = np.gradient(xy, axis=0)
                    nrm = np.hypot(d[:, 0], d[:, 1])
                    nrm[nrm == 0] = 1.0
                    nx, ny = -d[:, 1] / nrm, d[:, 0] / nrm
                    left = np.stack([xy[:, 0] + nx * SIDE_OFFSET_M, xy[:, 1] + ny * SIDE_OFFSET_M], axis=1)
                    right = np.stack([xy[:, 0] - nx * SIDE_OFFSET_M, xy[:, 1] - ny * SIDE_OFFSET_M], axis=1)
                    both = _hits(t_res, left, SIDE_REACH_M) & _hits(t_res, right, SIDE_REACH_M)
                    spans = runs(both.tolist(), al.tolist())
            for a, e in spans:
                if e > a:
                    n_hints += 1
                    yield BUILT_UP_KMH, [unproject(x, y) for x, y in xy[a:e + 1]], src
        if log:
            log("chains %d/%d, hints %d" % (min(b0 + BATCH, len(chains)), len(chains), n_hints))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--areas", required=True, help="landuse / place polygons (geojsonseq)")
    ap.add_argument("--roads", required=True, help="through roads (geojsonseq)")
    ap.add_argument("--signs", required=True, help="town sign points (geojsonseq)")
    ap.add_argument("--places", help="place nodes (geojsonseq)")
    ap.add_argument("--out", required=True, help="output geojsonseq of the hints")
    a = ap.parse_args()
    n = 0
    kinds = {}
    with open(a.out, "w", encoding="utf-8") as f:
        for kmh, pts, src in iter_builtup_hints(a.areas, a.roads, a.signs, a.places, log=lambda s: print(s, flush=True)):
            f.write(json.dumps({"type": "Feature", "properties": {"kmh": kmh, "src": src},
                                "geometry": {"type": "LineString", "coordinates": [[round(x, 6), round(y, 6)] for x, y in pts]}}) + "\n")
            n += 1
            kinds[src] = kinds.get(src, 0) + 1
    print("%s: %d hints %s" % (a.out, n, kinds))
    return 0


if __name__ == "__main__":
    sys.exit(main())
