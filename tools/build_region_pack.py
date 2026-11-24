#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Assemble an offline region pack and its catalogue entry (format v2). Python 3 standard library only.

A pack is up to three finished files: map (PMTiles), routing (Valhalla tiles.tar), places (SQLite address DB).
This script copies them into an output folder under the names the app expects, computes bytes and SHA-256 and
prints the catalogue entry; with --catalogue it also merges the entry into a regions.json (replacing an entry
with the same id; v1 flat entries already in the file are converted to v2).

Usage:
  build_region_pack.py --id oberpfalz --name Oberpfalz --out packs/ \\
      --map oberpfalz.pmtiles --routing valhalla-tiles/tiles.tar --places oberpfalz-places.sqlite \\
      [--catalogue packs/regions.json]
  build_region_pack.py --selftest

File names in the folder: <id>.pmtiles, <id>-tiles.tar, <id>-places.sqlite. At least one file is required; a
region with fewer files shows up in the app as "partly installed".

Compressed transfer (default): next to the routing and places files the script writes <name>.gz (deterministic gzip,
level 6 or --gzip-level, mtime 0, no file name in the header) and adds to the file entry
  "transfer": {"encoding": "gzip", "url": "<name>.gz", "bytes": ..., "sha256": "<sha of the .gz bytes>"}
when the .gz is smaller than the plain file (else the .gz is deleted and the entry stays plain). url/bytes/sha256 of the
entry still describe the plain file, which the app installs. Upload BOTH the plain files and the .gz files: older apps
ignore "transfer" and download the plain url. Maps are never compressed (their tiles are already gzip inside).
--no-compress writes no .gz and no "transfer" (and removes a stale <name>.gz in --out).

Hosting on your own server (the folder holds the three files, the .gz files and regions.json):
  cd packs && python -m http.server 8080
then type  http://<your-pc-ip>:8080  as the map server in the app (Offline maps). Entry "url" values are
relative to that address. Copy the entry (or the whole regions.json) into
app/src/main/assets/regions.json to ship it with the app.
"""
import argparse
import gzip
import hashlib
import json
import os
import re
import shutil
import sys
import tempfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import routing_check  # noqa: E402
import unittest

KINDS = (  # download order in the app
    ("map", ".pmtiles", "{id}.pmtiles"),
    ("routing", ".tar", "{id}-tiles.tar"),
    ("places", ".sqlite", "{id}-places.sqlite"),
)
ID_RE = re.compile(r"[a-z0-9][a-z0-9_-]*")
COMPRESSED_KINDS = ("routing", "places")  # maps are never compressed: their tiles are already gzip inside
GZ = ".gz"
DEFAULT_GZIP_LEVEL = 6


def sha256_and_size(path):
    digest = hashlib.sha256()
    size = 0
    with open(path, "rb") as f:
        while True:
            chunk = f.read(1 << 20)
            if not chunk:
                break
            digest.update(chunk)
            size += len(chunk)
    return digest.hexdigest(), size


class _HashingWriter:
    """File-like sink that writes to a file and counts and hashes the bytes (the .gz is hashed while it is written)."""

    def __init__(self, handle):
        self.handle = handle
        self.digest = hashlib.sha256()
        self.size = 0

    def writable(self):
        return True

    def write(self, data):
        self.handle.write(data)
        self.digest.update(data)
        self.size += len(data)
        return len(data)

    def flush(self):
        self.handle.flush()


def sha256_size_and_gzip(path, gz_path, level):
    """One pass over path: (plain sha256, plain size, gz sha256, gz size). Writes gz_path as ONE deterministic gzip member
    (mtime 0, empty file name), through a temp file renamed at the end."""
    digest = hashlib.sha256()
    size = 0
    tmp = gz_path + ".tmp"
    try:
        with open(path, "rb") as f, open(tmp, "wb") as out:
            sink = _HashingWriter(out)
            with gzip.GzipFile(filename="", mode="wb", compresslevel=level, fileobj=sink, mtime=0) as packed:
                while True:
                    chunk = f.read(1 << 20)
                    if not chunk:
                        break
                    digest.update(chunk)
                    packed.write(chunk)
                    size += len(chunk)
        os.replace(tmp, gz_path)
    except BaseException:
        if os.path.exists(tmp):
            os.remove(tmp)
        raise
    return digest.hexdigest(), size, sink.digest.hexdigest(), sink.size


def _remove(path):
    try:
        os.remove(path)
    except FileNotFoundError:
        pass


def build_pack(region_id, name, sources, out_dir, compress=True, level=DEFAULT_GZIP_LEVEL):
    """sources: {kind: path}. Copies the files into out_dir and returns the v2 catalogue entry.

    compress: routing and places also get <name>.gz and a "transfer" block when the .gz is smaller."""
    if not ID_RE.fullmatch(region_id):
        raise ValueError("region id must be lowercase letters, digits, - or _: %r" % region_id)
    if not name.strip():
        raise ValueError("region name is empty")
    if not sources:
        raise ValueError("give at least one of --map, --routing, --places")
    if not isinstance(level, int) or not 1 <= level <= 9:
        raise ValueError("gzip level must be 1 to 9")
    os.makedirs(out_dir, exist_ok=True)
    files = []
    for kind, ext, pattern in KINDS:
        src = sources.get(kind)
        if src is None:
            continue
        if not os.path.isfile(src):
            raise ValueError("%s file not found: %s" % (kind, src))
        file_name = pattern.format(id=region_id)
        dest = os.path.join(out_dir, file_name)
        if os.path.abspath(src) != os.path.abspath(dest):
            shutil.copyfile(src, dest)
        gz_path = dest + GZ
        transfer = None
        if compress and kind in COMPRESSED_KINDS:
            sha, size, gz_sha, gz_size = sha256_size_and_gzip(dest, gz_path, level)
            if 0 < gz_size < size:
                transfer = {"encoding": "gzip", "url": file_name + GZ, "bytes": gz_size, "sha256": gz_sha}
            else:
                _remove(gz_path)  # not smaller: the plain file only
        else:
            _remove(gz_path)  # a stale .gz of an earlier run must not lie next to a new plain file
            sha, size = sha256_and_size(dest)
        if size <= 0:
            raise ValueError("%s file is empty: %s" % (kind, src))
        entry = {"kind": kind, "name": file_name, "url": file_name, "bytes": size, "sha256": sha}
        if transfer:
            entry["transfer"] = transfer
        files.append(entry)
    return {"id": region_id, "name": name, "files": files}


def v1_to_v2(entry):
    if "files" in entry:
        return entry
    return {
        "id": entry["id"],
        "name": entry["name"],
        "files": [{
            "kind": "map",
            "name": entry["fileName"],
            "url": entry.get("urlPath", entry["fileName"]),
            "bytes": entry["sizeBytes"],
            "sha256": entry["sha256"],
        }],
    }


def merge_catalogue(path, entry):
    """Writes entry into the catalogue at path (created when missing); returns the catalogue dict."""
    catalogue = {"regions": []}
    if os.path.isfile(path):
        with open(path, encoding="utf-8") as f:
            catalogue = json.load(f)
    regions = [v1_to_v2(r) for r in catalogue.get("regions", []) if r.get("id") != entry["id"]]
    regions.append(entry)
    regions.sort(key=lambda r: r["id"])
    result = {"version": 2, "regions": regions}
    folder = os.path.dirname(os.path.abspath(path))
    os.makedirs(folder, exist_ok=True)
    fd, tmp = tempfile.mkstemp(dir=folder, suffix=".tmp")
    with os.fdopen(fd, "w", encoding="utf-8", newline="\n") as f:
        json.dump(result, f, indent=2)
        f.write("\n")
    os.replace(tmp, path)
    return result


class SelfTest(unittest.TestCase):
    def setUp(self):
        self.root = tempfile.mkdtemp()

    def tearDown(self):
        shutil.rmtree(self.root, ignore_errors=True)

    def _file(self, name, data):
        path = os.path.join(self.root, name)
        with open(path, "wb") as f:
            f.write(data)
        return path

    def test_entry_has_size_and_hash_for_each_kind(self):
        m = self._file("a.bin", b"map-bytes")
        t = self._file("b.bin", b"tiles")
        p = self._file("c.bin", b"places!!")
        out = os.path.join(self.root, "out")
        entry = build_pack("demo", "Demo", {"map": m, "routing": t, "places": p}, out)
        self.assertEqual([f["kind"] for f in entry["files"]], ["map", "routing", "places"])
        self.assertEqual([f["name"] for f in entry["files"]], ["demo.pmtiles", "demo-tiles.tar", "demo-places.sqlite"])
        self.assertEqual([f["bytes"] for f in entry["files"]], [9, 5, 8])
        self.assertEqual(entry["files"][0]["sha256"], hashlib.sha256(b"map-bytes").hexdigest())
        for f in entry["files"]:
            self.assertTrue(os.path.isfile(os.path.join(out, f["name"])))
            self.assertEqual(f["url"], f["name"])

    def test_partial_pack_and_validation(self):
        m = self._file("a.bin", b"x")
        entry = build_pack("demo", "Demo", {"routing": m}, os.path.join(self.root, "o"))
        self.assertEqual([f["kind"] for f in entry["files"]], ["routing"])
        with self.assertRaises(ValueError):
            build_pack("Bad Id", "Demo", {"map": m}, self.root)
        with self.assertRaises(ValueError):
            build_pack("demo", "Demo", {}, self.root)
        with self.assertRaises(ValueError):
            build_pack("demo", "Demo", {"map": os.path.join(self.root, "missing")}, self.root)
        with self.assertRaises(ValueError):
            build_pack("demo", "Demo", {"map": self._file("e.bin", b"")}, os.path.join(self.root, "o2"))

    def test_merge_replaces_same_id_and_converts_v1(self):
        cat = os.path.join(self.root, "regions.json")
        with open(cat, "w", encoding="utf-8") as f:
            json.dump({"regions": [
                {"id": "old", "name": "Old", "fileName": "old.pmtiles", "sizeBytes": 5,
                 "sha256": "a" * 64, "urlPath": "old.pmtiles"},
                {"id": "demo", "name": "Stale", "fileName": "demo.pmtiles", "sizeBytes": 1,
                 "sha256": "b" * 64, "urlPath": "demo.pmtiles"},
            ]}, f)
        m = self._file("a.bin", b"map")
        entry = build_pack("demo", "Demo", {"map": m}, os.path.join(self.root, "o"))
        result = merge_catalogue(cat, entry)
        self.assertEqual(result["version"], 2)
        self.assertEqual([r["id"] for r in result["regions"]], ["demo", "old"])
        self.assertEqual(result["regions"][0]["name"], "Demo")
        self.assertEqual(result["regions"][1]["files"][0]["bytes"], 5)
        with open(cat, encoding="utf-8") as f:
            self.assertEqual(json.load(f), result)

    def test_routing_and_places_get_a_gzip_transfer(self):
        data = b"routing tiles " * 500
        t = self._file("b.bin", data)
        m = self._file("a.bin", b"M" * 2000)
        out = os.path.join(self.root, "out")
        entry = build_pack("demo", "Demo", {"map": m, "routing": t}, out)
        files = {f["kind"]: f for f in entry["files"]}
        self.assertNotIn("transfer", files["map"])
        self.assertFalse(os.path.exists(os.path.join(out, "demo.pmtiles.gz")))
        tr = files["routing"]["transfer"]
        self.assertEqual((tr["encoding"], tr["url"]), ("gzip", "demo-tiles.tar.gz"))
        with open(os.path.join(out, tr["url"]), "rb") as f:
            gz = f.read()
        self.assertEqual((tr["bytes"], tr["sha256"]), (len(gz), hashlib.sha256(gz).hexdigest()))
        self.assertEqual(gzip.decompress(gz), data)
        self.assertEqual((files["routing"]["bytes"], files["routing"]["sha256"]), (len(data), hashlib.sha256(data).hexdigest()))


def main(argv=None):
    ap = argparse.ArgumentParser(description="Build an offline region pack and its catalogue entry (v2).")
    ap.add_argument("--id", dest="region_id")
    ap.add_argument("--name")
    ap.add_argument("--map", help="PMTiles map file")
    ap.add_argument("--routing", help="Valhalla tiles.tar")
    ap.add_argument("--places", help="SQLite address DB from build_address_db.py")
    ap.add_argument("--out", help="output folder for the renamed files")
    ap.add_argument("--catalogue", help="regions.json to merge the entry into")
    ap.add_argument("--no-compress", action="store_true", help="no .gz files and no \"transfer\" blocks")
    ap.add_argument("--gzip-level", type=int, default=DEFAULT_GZIP_LEVEL, help="gzip level 1 to 9 (default 6)")
    ap.add_argument("--skip-routing-check", action="store_true",
                    help="ship a routing file even without highway/main-road tiles (it cannot route beyond a few km)")
    ap.add_argument("--selftest", action="store_true", help="run the built-in tests and exit")
    args = ap.parse_args(argv)
    if args.selftest:
        suite = unittest.defaultTestLoader.loadTestsFromTestCase(SelfTest)
        return 0 if unittest.TextTestRunner(verbosity=2).run(suite).wasSuccessful() else 1
    if not (args.region_id and args.name and args.out):
        ap.error("--id, --name and --out are required")
    if not 1 <= args.gzip_level <= 9:
        ap.error("--gzip-level must be 1 to 9")
    sources = {k: getattr(args, k) for k in ("map", "routing", "places") if getattr(args, k)}
    if args.routing and not args.skip_routing_check:
        try:
            print(routing_check.describe(routing_check.check(args.routing)), file=sys.stderr)
        except (routing_check.RoutingCheckError, OSError) as e:
            print("error: %s" % e, file=sys.stderr)
            return 2
    try:
        entry = build_pack(args.region_id, args.name, sources, args.out, compress=not args.no_compress,
                           level=args.gzip_level)
        if args.catalogue:
            merge_catalogue(args.catalogue, entry)
    except ValueError as e:
        print("error: %s" % e, file=sys.stderr)
        return 2
    print(json.dumps(entry, indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
