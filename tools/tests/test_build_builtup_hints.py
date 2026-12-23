import json
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))
import build_builtup_hints as bb  # noqa: E402


class RoadRules(unittest.TestCase):
    def test_through_roads_without_speed_info(self):
        self.assertTrue(bb.road_wanted({"highway": "secondary"}))
        self.assertTrue(bb.road_wanted({"highway": "unclassified", "name": "Dorfstrasse"}))

    def test_skips_tagged_zone_residential_and_motorroad(self):
        self.assertFalse(bb.road_wanted({"highway": "secondary", "maxspeed": "70"}))
        self.assertFalse(bb.road_wanted({"highway": "secondary", "maxspeed:forward": "50"}))
        self.assertFalse(bb.road_wanted({"highway": "tertiary", "zone:maxspeed": "DE:30"}))
        self.assertFalse(bb.road_wanted({"highway": "tertiary", "maxspeed:type": "DE:rural"}))
        self.assertFalse(bb.road_wanted({"highway": "residential"}))
        self.assertFalse(bb.road_wanted({"highway": "trunk"}))
        self.assertFalse(bb.road_wanted({"highway": "primary", "motorroad": "yes"}))


class Chains(unittest.TestCase):
    def test_joins_split_ways_end_to_end(self):
        ways = [("B1", [(10.0, 50.0), (10.001, 50.0)]), ("B1", [(10.002, 50.0), (10.001, 50.0)]), ("B1", [(10.002, 50.0), (10.003, 50.0)])]
        chains = bb.build_chains(ways)
        self.assertEqual(len(chains), 1)
        pts = chains[0][1]
        self.assertEqual(len(pts), 4)
        xs = [p[0] for p in pts]
        self.assertEqual(xs, sorted(xs) if xs[0] < xs[-1] else sorted(xs, reverse=True))

    def test_junction_of_three_and_other_ref_stay_apart(self):
        ways = [("B1", [(10.0, 50.0), (10.001, 50.0)]), ("B1", [(10.001, 50.0), (10.002, 50.0)]),
                ("L2", [(10.001, 50.0), (10.001, 50.001)])]
        self.assertEqual(len(bb.build_chains(ways)), 3)
        ways = [("B1", [(10.0, 50.0), (10.001, 50.0)]), ("B2", [(10.001, 50.0), (10.002, 50.0)])]
        self.assertEqual(len(bb.build_chains(ways)), 2)

    def test_closed_way_and_ring_do_not_hang(self):
        ring = ("", [(10.0, 50.0), (10.001, 50.0), (10.001, 50.001), (10.0, 50.0)])
        self.assertEqual(len(bb.build_chains([ring])), 1)
        a = ("", [(10.0, 50.0), (10.001, 50.0)])
        b = ("", [(10.001, 50.0), (10.0, 50.0)])
        self.assertGreaterEqual(len(bb.build_chains([a, b])), 1)


class Geometry(unittest.TestCase):
    def test_projection_round_trip_and_scale(self):
        lon, lat = bb.unproject(*bb.project(12.1, 49.0))
        self.assertAlmostEqual(lon, 12.1, places=7)
        self.assertAlmostEqual(lat, 49.0, places=7)
        x0, y0 = bb.project(12.0, 49.0)
        x1, y1 = bb.project(12.0, 49.001)
        self.assertAlmostEqual(y1 - y0, 111.2, delta=0.5)

    def test_densify_steps(self):
        pts, along = bb.densify([(0.0, 0.0), (100.0, 0.0)], step=20.0)
        self.assertEqual(len(pts), 6)
        self.assertAlmostEqual(along[-1], 100.0)


class Decisions(unittest.TestCase):
    def along(self, n, step=40.0):
        return [i * step for i in range(n)]

    def test_merge_positions(self):
        self.assertEqual(bb.merge_positions([500.0, 20.0, 60.0, 1000.0]), [40.0, 500.0, 1000.0])

    def test_village_between_two_signs_rural_between_villages_stays_free(self):
        n = 100  # 4 km chain
        al = self.along(n)
        near = [(10 <= i <= 30) or (70 <= i <= 90) for i in range(n)]  # village A 400..1200 m, village B 2800..3600 m
        # entry A, exit A, entry B, exit B
        spans = bb.decide_with_signs(al, near, [400.0, 1240.0, 2760.0, 3640.0])
        self.assertEqual(spans, [(10, 31), (69, 91)])

    def test_end_interval_needs_more_evidence_and_sign_on_one_side(self):
        n = 40
        al = self.along(n)
        near = [i >= 20 for i in range(n)]  # chain starts rural, ends in a village; exit sign at the very end
        self.assertEqual(bb.decide_with_signs(al, near, [800.0]), [(20, 39)])
        self.assertEqual(bb.decide_with_signs(al, [i >= 30 for i in range(n)], [800.0]), [])

    def test_runs_fallback(self):
        flags = [False] * 5 + [True] * 4 + [False] * 5  # 160 m: too short
        self.assertEqual(bb.runs(flags, self.along(14)), [])
        flags = [False] * 2 + [True] * 10 + [False] * 2 + [True] * 10 + [False] * 5  # 80 m gap bridged
        self.assertEqual(bb.runs(flags, self.along(29)), [(2, 23)])


def _write(path, rows):
    with open(path, "w") as f:
        for r in rows:
            f.write(json.dumps(r) + "\n")


def _poly(lon0, lat0, lon1, lat1, landuse="residential"):
    return {"type": "Feature", "properties": {"landuse": landuse}, "geometry": {"type": "Polygon", "coordinates": [[
        [lon0, lat0], [lon1, lat0], [lon1, lat1], [lon0, lat1], [lon0, lat0]]]}}


def _road(coords, **tags):
    props = {"highway": "secondary", "ref": "B1"}
    props.update(tags)
    return {"type": "Feature", "properties": props, "geometry": {"type": "LineString", "coordinates": coords}}


def _pt(lon, lat):
    return {"type": "Feature", "properties": {"traffic_sign": "city_limit"}, "geometry": {"type": "Point", "coordinates": [lon, lat]}}


class EndToEnd(unittest.TestCase):
    def setUp(self):
        try:
            import shapely  # noqa: F401
        except ImportError:
            self.skipTest("shapely not installed")
        self.d = tempfile.mkdtemp()

    def p(self, name):
        return os.path.join(self.d, name)

    def test_village_split_into_short_ways_with_signs(self):
        # 3 ways of ~250 m each (a village crossing split by tag changes), houses along the middle, signs at 12.0005 and 12.0090
        _write(self.p("a.gjs"), [_poly(12.0005, 49.0002, 12.0090, 49.001), _poly(12.0005, -49.0, 12.0090, -48.99)])
        _write(self.p("r.gjs"), [
            _road([[11.995, 49.0], [12.003, 49.0]]),
            _road([[12.003, 49.0], [12.006, 49.0]]),
            _road([[12.006, 49.0], [12.015, 49.0]]),
            _road([[11.995, 49.0], [12.015, 49.0]], maxspeed="70"),
        ])
        _write(self.p("s.gjs"), [_pt(12.0005, 49.00008), _pt(12.0090, 49.00008)])
        hints = list(bb.iter_builtup_hints(self.p("a.gjs"), self.p("r.gjs"), self.p("s.gjs")))
        self.assertEqual(len(hints), 1)
        kmh, pts, src = hints[0]
        self.assertEqual((kmh, src), (50, "sign"))
        self.assertLess(abs(pts[0][0] - 12.0005), 0.0007)
        self.assertLess(abs(pts[-1][0] - 12.0090), 0.0007)

    def test_signs_without_nearby_houses_give_nothing(self):
        _write(self.p("a.gjs"), [_poly(12.5, 49.5, 12.51, 49.51)])
        _write(self.p("r.gjs"), [_road([[11.995, 49.0], [12.015, 49.0]])])
        _write(self.p("s.gjs"), [_pt(12.0, 49.00008), _pt(12.01, 49.00008)])
        self.assertEqual(list(bb.iter_builtup_hints(self.p("a.gjs"), self.p("r.gjs"), self.p("s.gjs"))), [])

    def test_fallback_needs_houses_on_both_sides(self):
        _write(self.p("s.gjs"), [])
        _write(self.p("r.gjs"), [_road([[11.99, 49.0], [12.02, 49.0]])])
        # houses on both sides along 12.000..12.008 (about 580 m)
        both = [_poly(12.000, 49.00012, 12.008, 49.0008), _poly(12.000, 48.9992, 12.008, 48.99988)]
        _write(self.p("a.gjs"), both)
        hints = list(bb.iter_builtup_hints(self.p("a.gjs"), self.p("r.gjs"), self.p("s.gjs")))
        self.assertEqual(len(hints), 1)
        self.assertEqual(hints[0][2], "area")
        # one side only (an estate beside a bypass): nothing
        _write(self.p("a.gjs"), both[:1])
        self.assertEqual(list(bb.iter_builtup_hints(self.p("a.gjs"), self.p("r.gjs"), self.p("s.gjs"))), [])

    def test_place_areas_and_boundaries_are_not_evidence(self):
        big = {"type": "Feature", "properties": {"place": "village", "landuse": "farmland"}, "geometry": {"type": "Polygon", "coordinates": [[
            [11.9, 48.9], [12.1, 48.9], [12.1, 49.1], [11.9, 49.1], [11.9, 48.9]]]}}
        bound = _poly(11.9, 48.9, 12.1, 49.1)
        bound["properties"]["boundary"] = "administrative"
        _write(self.p("a.gjs"), [big, bound])
        _write(self.p("r.gjs"), [_road([[11.99, 49.0], [12.02, 49.0]])])
        _write(self.p("s.gjs"), [])
        self.assertEqual(list(bb.iter_builtup_hints(self.p("a.gjs"), self.p("r.gjs"), self.p("s.gjs"))), [])


if __name__ == "__main__":
    unittest.main()
