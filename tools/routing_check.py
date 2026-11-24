#!/usr/bin/env python3
"""Checks a Valhalla tile extract (tiles.tar) before it is shipped to the car app.

Valhalla routes over a road hierarchy: level 0 (highways), level 1 (main roads), level 2 (local roads). It searches the
local level only a few kilometres around the start and the destination; everything in between must go up to levels 1
and 0. An extract built WITHOUT the hierarchy stages has level 2 only: it loads without an error, but every route
longer than a few kilometres ends in "No route found". (This happened on 2026-11-23 with a home build of Germany:
867 tiles, all level 2, 4.7 GB.)

The check reads only the extract's index.bin (written first by valhalla_build_extract), so it takes seconds even for a
5 GB file. It refuses an extract when
  - it has no index.bin (not made by valhalla_build_extract),
  - it has no level 0 or no level 1 tile (built without the hierarchy),
  - an index entry points outside the file.

Standard library only.

    python tools/routing_check.py germany-tiles.tar            # prints the summary, exit 1 when it is not usable
"""
import argparse
import collections
import os
import struct
import sys

BLOCK = 512
INDEX_NAME = "index.bin"
ENTRY = struct.Struct("<QII")  # offset in the tar, tile id (level | tile index << 3), size in bytes
LEVEL_NAMES = {0: "highways", 1: "main roads", 2: "local roads", 3: "transit"}


class RoutingCheckError(Exception):
    pass


def _cstr(block, off, length):
    raw = block[off:off + length]
    end = raw.find(b"\0")
    return (raw if end < 0 else raw[:end]).decode("utf-8", "replace")


def _size(block):
    if block[124] & 0x80:  # base-256
        value = 0
        for b in block[125:136]:
            value = (value << 8) | b
        return value
    text = _cstr(block, 124, 12).strip()
    return int(text, 8) if text else 0


def _pax(data):
    out = {}
    pos = 0
    while pos < len(data):
        space = data.find(b" ", pos)
        if space < 0:
            break
        try:
            length = int(data[pos:space])
        except ValueError:
            break
        if length <= 0:
            break
        record = data[space + 1:pos + length - 1].decode("utf-8", "replace")
        key, _, value = record.partition("=")
        out[key] = value
        pos += length
    return out


def read_index(path):
    """The raw index.bin of the extract (the first file entry of the tar), or raises RoutingCheckError."""
    try:
        return _read_index(path)
    except (ValueError, UnicodeError) as error:  # a header that is not a tar header
        raise RoutingCheckError("%s is not a tar file made by valhalla_build_extract (%s)" % (path, error))


def _read_index(path):
    with open(path, "rb") as f:
        pax_path = None
        for _ in range(8):  # index.bin comes first; allow a few pax / long-name records before it
            block = f.read(BLOCK)
            if len(block) < BLOCK or not any(block):
                break
            kind = chr(block[156]) if block[156] else "0"
            size = _size(block)
            padded = (size + BLOCK - 1) // BLOCK * BLOCK
            if kind in ("x", "L"):
                data = f.read(padded)[:size]
                pax_path = _pax(data).get("path") if kind == "x" else data.rstrip(b"\0").decode("utf-8", "replace")
                continue
            name = pax_path or _cstr(block, 0, 100)
            pax_path = None
            if kind in ("0", "7") and os.path.basename(name) == INDEX_NAME:
                return f.read(size)
            f.seek(padded, os.SEEK_CUR)
    raise RoutingCheckError("%s has no %s at its start: not a tile extract made by valhalla_build_extract" % (path, INDEX_NAME))


def summary(path):
    """Tile counts and bytes per hierarchy level, read from index.bin."""
    index = read_index(path)
    if len(index) % ENTRY.size:
        raise RoutingCheckError("%s: index.bin has a size that is not a multiple of %d" % (path, ENTRY.size))
    file_size = os.path.getsize(path)
    tiles = collections.Counter()
    level_bytes = collections.Counter()
    for i in range(len(index) // ENTRY.size):
        offset, tile_id, size = ENTRY.unpack_from(index, i * ENTRY.size)
        if offset + size > file_size:
            raise RoutingCheckError("%s: index entry %d points past the end of the file (truncated copy?)" % (path, i))
        level = tile_id & 7
        tiles[level] += 1
        level_bytes[level] += size
    return {"path": path, "bytes": file_size, "tiles": sum(tiles.values()),
            "levels": {lvl: {"tiles": tiles[lvl], "bytes": level_bytes[lvl]} for lvl in sorted(tiles)}}


def check(path):
    """Raises RoutingCheckError when the extract cannot route beyond a few kilometres; returns the summary."""
    info = summary(path)
    if info["tiles"] == 0:
        raise RoutingCheckError("%s has no tiles" % path)
    missing = [lvl for lvl in (0, 1) if info["levels"].get(lvl, {}).get("tiles", 0) == 0]
    if missing:
        raise RoutingCheckError(
            "%s has no %s tiles (levels present: %s). It was built without Valhalla's hierarchy stages and can route "
            "only a few kilometres. Rebuild it with tools/build_routing.py (valhalla_build_tiles without -e, "
            "mjolnir.hierarchy and mjolnir.shortcuts true)." % (
                path, " and no ".join("level %d (%s)" % (l, LEVEL_NAMES[l]) for l in missing),
                ", ".join("%d: %d tiles" % (l, v["tiles"]) for l, v in info["levels"].items())))
    return info


def describe(info):
    lines = ["%s: %d bytes, %d tiles" % (info["path"], info["bytes"], info["tiles"])]
    for level, v in info["levels"].items():
        lines.append("  level %d (%s): %d tiles, %.0f MB" % (level, LEVEL_NAMES.get(level, "?"), v["tiles"], v["bytes"] / 1e6))
    return "\n".join(lines)


def main(argv=None):
    ap = argparse.ArgumentParser(description="Check a Valhalla tile extract (tiles.tar) for the road hierarchy.")
    ap.add_argument("tar", nargs="+", help="tile extract(s) to check")
    args = ap.parse_args(argv)
    status = 0
    for path in args.tar:
        try:
            print(describe(check(path)))
            print("  OK: highways, main roads and local roads present")
        except (RoutingCheckError, OSError) as error:
            print("NOT USABLE: %s" % error, file=sys.stderr)
            status = 1
    return status


if __name__ == "__main__":
    sys.exit(main())
