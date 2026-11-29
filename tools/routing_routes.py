#!/usr/bin/env python3
"""Routes a Valhalla tile extract with real long-distance requests (pyvalhalla), before it is shipped.

routing_check.py proves that the hierarchy levels are there; this proves that routes are found across Germany.
Needs pyvalhalla (the same one build_routing.py uses). Exit code 1 when any route fails.

    valhalla-env/Scripts/python.exe tools/routing_routes.py routing/germany-tiles.tar
"""
import argparse
import json
import sys
import time

# (name, (lat, lon) from, (lat, lon) to): north, west, east, south-west to east, a short local one
ROUTES = (
    ("Regensburg -> Hamburg", (49.0134, 12.1016), (53.5511, 9.9937)),
    ("Regensburg -> Koeln", (49.0134, 12.1016), (50.9375, 6.9603)),
    ("Regensburg -> Berlin", (49.0134, 12.1016), (52.5200, 13.4050)),
    ("Muenchen -> Kiel", (48.1351, 11.5820), (54.3233, 10.1228)),
    ("Freiburg -> Dresden", (47.9990, 7.8421), (51.0504, 13.7373)),
    ("Neutraubling local", (48.9917, 12.1930), (49.0300, 12.1000)),
)


def run(tar, routes=ROUTES, actor_factory=None):
    """Returns [(name, km, hours, error)]; error is None for a route that was found."""
    if actor_factory is None:
        from valhalla import Actor, get_config
        actor = Actor(get_config(tile_extract=tar, tile_dir="", verbose=False))
    else:
        actor = actor_factory(tar)
    results = []
    for name, start, end in routes:
        try:
            request = {"locations": [{"lat": start[0], "lon": start[1]}, {"lat": end[0], "lon": end[1]}], "costing": "auto"}
            summary = json.loads(actor.route(json.dumps(request)))["trip"]["summary"]
            results.append((name, summary["length"], summary["time"] / 3600.0, None))
        except Exception as error:  # noqa: BLE001 - one failed route must not hide the others
            results.append((name, 0.0, 0.0, str(error)[:160]))
    return results


def main(argv=None):
    ap = argparse.ArgumentParser(description="Route a tile extract with real long routes.")
    ap.add_argument("tar", help="tile extract (tiles.tar)")
    args = ap.parse_args(argv)
    started = time.time()
    results = run(args.tar)
    failed = 0
    for name, km, hours, error in results:
        if error:
            failed += 1
            print("%-24s FAILED: %s" % (name, error))
        else:
            print("%-24s %7.1f km  %5.1f h" % (name, km, hours))
    print("%d of %d routes found in %.1f s" % (len(results) - failed, len(results), time.time() - started))
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
