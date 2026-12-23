#!/usr/bin/env python3
"""Height table check (card height review 2026-12-14).

usage: check_tile_heights.py [web-css-or-page-file]

Always: reads TileSpecs from app/src/main/java/.../vehicle/ui/VehicleFormat.kt and checks that every spec adds up
(2*padV + label + value + note == height) and equals the review table.
With a web file (cn_web_html.c, app.css or index.html): compares the CSS variables --th / --pv / --vs of the phone default,
the #tiles (Car wide), and #ctl / #bh (hero wide) rules with the app table, and the small-tile (.g.s) values with the web-only 76 px.
Exit 0 = equal, 1 = differences, 2 = cannot read.
"""
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
KT = os.path.join(ROOT, "app", "src", "main", "java", "com", "smsoft", "carnavigationhelper", "vehicle", "ui", "VehicleFormat.kt")
REVIEW = {"CAR_WIDE": (86, 7, 22, 32, 18, 28), "CHARGE_WIDE": (112, 8, 22, 56, 18, 30), "HERO_WIDE": (112, 8, 22, 56, 18, 48), "PHONE": (96, 10, 22, 36, 18, 30)}
WEB_SMALL = {"th": 76, "pv": 8, "lh": 20, "vs": 22}


def app_specs():
    s = open(KT, encoding="utf-8").read()
    out = {}
    for m in re.finditer(r"val (\w+) = TileSpec\(heightDp = (\d+), padV = (\d+), labelDp = (\d+), valueDp = (\d+), noteDp = (\d+), valueSp = (\d+)\)", s):
        out[m.group(1)] = tuple(int(x) for x in m.groups()[1:])
    return out


def css_vars(text, selector_re):
    """Variables --th/--pv/--lh/--vs set in the first rule whose selector matches."""
    for m in re.finditer(r"([^{}]+)\{([^{}]*)\}", text):
        if re.search(selector_re, m.group(1)):
            v = dict((k, int(n)) for k, n in re.findall(r"--(th|pv|lh|vs)\s*:\s*(\d+)px", m.group(2)))
            if v:
                yield v


def main():
    bad = []
    specs = app_specs()
    for name, want in REVIEW.items():
        got = specs.get(name)
        if got != want:
            bad.append("app %s = %s, review table %s" % (name, got, want))
        elif got[0] != 2 * got[1] + got[2] + got[3] + got[4]:
            bad.append("app %s does not add up" % name)
    if len(sys.argv) > 1:
        try:
            web = open(sys.argv[1], encoding="utf-8").read()
        except OSError as e:
            print("cannot read", sys.argv[1], e)
            return 2
        checks = [
            ("phone default (:root)", r"^\s*:root\s*$", specs["PHONE"], ("th", "pv", "vs")),
            ("Car wide (#tiles)", r"#tiles", specs["CAR_WIDE"], ("th", "pv", "vs")),
            ("Charge wide (#ctl)", r"#ctl", specs["CHARGE_WIDE"], ("th", "pv")),
            ("Battery heroes wide (#bh)", r"#bh\b", specs["HERO_WIDE"], ("th", "pv")),
        ]
        for label, sel, spec, keys in checks:
            found = list(css_vars(web, sel))
            if not found:
                bad.append("web: no --th/--pv/--vs rule for %s" % label)
                continue
            want = {"th": spec[0], "pv": spec[1], "vs": spec[5]}
            merged = {}
            for v in found:
                merged.update(v)
            for k in keys:
                if merged.get(k) != want[k]:
                    bad.append("web %s: --%s = %s, app %s" % (label, k, merged.get(k), want[k]))
        small = {}
        for v in css_vars(web, r"\.g\.s"):
            small.update(v)
        for k, w in WEB_SMALL.items():
            if small.get(k) != w:
                bad.append("web small tiles (.g.s): --%s = %s, table %s" % (k, small.get(k), w))
    for b in bad:
        print("DIFF", b)
    print("tile heights: %s" % ("EQUAL" if not bad else "%d difference(s)" % len(bad)))
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
