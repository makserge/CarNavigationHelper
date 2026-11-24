#!/usr/bin/env python3
"""Build an "Update from USB" pack for the CarNavigationHelper app (standard library only).

The pack is a folder ``carnav-update`` with ``MANIFEST.json`` and the files. Copy it to the stick as
``<stick>\\Android\\data\\<application id>\\files\\carnav-update\\`` (the exact path is written to README.txt). In the app:
Settings -> Offline data -> Import from USB. The format is described in README.md ("Update from USB") and tools/README_REGION_PACKS.md.

Sources (any mix, at least one):
  --region-dir DIR     a region folder: manifest.json (version, optional id) + <id>.pmtiles|map.pmtiles,
                       places.sqlite|<id>-places.sqlite, *tiles.tar|routing.tar. The folder name is the region id.
  --map/--places/--routing FILE   explicit files of one region, with --region-id (and --version)
  --routing-group ID   the id of a routing file that several regions share (germany-<hash>-tiles.tar)
  --chargers FILE      a charger database (chargers/*.sqlite); may be given several times

The output folder is required (there is no default). The tool copies the files into <out>/carnav-update under the names
the app's catalogue uses, computing size and SHA-256 while it copies.

Compression (default): routing, places and charger files (and any file of 4 GiB or more) are written as ONE gzip stream
split into numbered parts <file>.gz.001, .002, ... of --part-size MiB each (default 2048, the last part is shorter), so
every file on the stick stays below the FAT32 limit of 4 GiB - 1. The manifest then has formatVersion 2 and a "transfer"
block per compressed item; the app joins the parts, checks each part's size and SHA-256 and unpacks them while it
imports (the installed file is the plain file). Maps below 4 GiB stay plain (their tiles are already compressed).
--no-compress writes the old plain format 1 (readable by older apps); a file of 4 GiB or more is then an error.
"""
import argparse
import datetime
import gzip
import hashlib
import json
import os
import re
import shutil
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import routing_check  # noqa: E402

FORMAT_VERSION = 2        # written when at least one item is compressed (has "transfer")
FORMAT_VERSION_PLAIN = 1  # plain files only (--no-compress, or nothing worth compressing); older apps read only this
PACK_FOLDER = "carnav-update"
FAT32_LIMIT = 4 * 1024 * 1024 * 1024  # a file of this size or more does not fit on FAT32
MARGIN = 64 * 1024 * 1024
MAX_MANIFEST_BYTES = 256 * 1024     # the app's UsbLimits.MAX_MANIFEST_BYTES
MANIFEST_BYTES_PER_PART = 230       # one part entry with indent=2, rounded up
MIB = 1024 * 1024
DEFAULT_PART_SIZE = 2048 * MIB
MAX_PART_SIZE_MIB = 4095   # 4095 MiB < 4 GiB - 1 byte
MAX_PARTS = 999            # part names end in .gz.001 .. .gz.999 (the app's limit)
MAX_UNPACKED_BYTES = 64 * 1024 * 1024 * 1024  # the app's cap for an installed file that comes compressed
DEFAULT_GZIP_LEVEL = 6
COMPRESSED_KINDS = ("routing", "places", "chargers")
OWN_FILE_RE = re.compile(r"(?i)^(MANIFEST\.json|.+\.pmtiles|.+\.tar|.+\.sqlite|.+\.gz\.[0-9]{3})$")
ID_RE = re.compile(r"^[a-z0-9][a-z0-9_-]{1,40}$")
CHARGER_NAME_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,79}\.sqlite$")
ROUTING_HASHED_RE = re.compile(r"^([a-z0-9][a-z0-9_-]{1,40})-([0-9a-f]{8,64})-tiles\.tar$")
BUFFER = 1024 * 1024


class PackError(Exception):
    """A problem the user can fix (bad argument, missing file)."""


class Source:
    def __init__(self, kind, item_id, version, path, name):
        self.kind = kind          # map | routing | places | chargers
        self.item_id = item_id    # region id, routing group id, or None for chargers
        self.version = version
        self.path = path
        self.name = name          # the file name inside the pack (the name the app's catalogue uses)

    def __repr__(self):
        return "Source(%s, %s, %s)" % (self.kind, self.item_id, self.name)


def check_id(value, what="region id"):
    if not isinstance(value, str) or not ID_RE.match(value):
        raise PackError("%s %r is not valid (lower case letters, digits, '-' and '_', 2 to 41 characters)" % (what, value))
    return value


def read_region_manifest(folder):
    """version and id of a region folder's manifest.json (missing file: both None)."""
    path = os.path.join(folder, "manifest.json")
    if not os.path.isfile(path):
        return None, None
    try:
        with open(path, "r", encoding="utf-8-sig") as handle:
            data = json.load(handle)
    except (OSError, ValueError) as error:
        raise PackError("%s cannot be read: %s" % (path, error))
    if not isinstance(data, dict):
        raise PackError("%s is not a JSON object" % path)
    version = data.get("version")
    if isinstance(version, (int, float)) and not isinstance(version, bool):
        version = str(version)
    if version is not None and not isinstance(version, str):
        raise PackError("%s: version must be a string or a number" % path)
    region_id = data.get("regionId", data.get("id"))
    return (version.strip() if version else None), (region_id if isinstance(region_id, str) else None)


def routing_name_and_id(path, item_id):
    """(file name in the pack, id) of a routing file. A shared file keeps its name germany-<hash>-tiles.tar."""
    base = os.path.basename(path)
    match = ROUTING_HASHED_RE.match(base)
    if match:
        group = match.group(1)
        if item_id and item_id != group:
            raise PackError("routing file %s belongs to the group %r, not %r" % (base, group, item_id))
        return base, group
    if not item_id:
        raise PackError("routing file %s needs --routing-group (or --region-id)" % base)
    check_id(item_id, "routing id")
    return item_id + "-tiles.tar", item_id


def first_existing(folder, names):
    for name in names:
        path = os.path.join(folder, name)
        if os.path.isfile(path):
            return path
    return None


def only_match(folder, pattern):
    found = sorted(n for n in os.listdir(folder) if re.match(pattern, n) and os.path.isfile(os.path.join(folder, n)))
    return os.path.join(folder, found[0]) if len(found) == 1 else None


def region_dir_sources(folder, version_arg):
    if not os.path.isdir(folder):
        raise PackError("region folder %s does not exist" % folder)
    version, manifest_id = read_region_manifest(folder)
    region_id = check_id(manifest_id or os.path.basename(os.path.normpath(folder)))
    version = version_arg or version
    if not version:
        raise PackError("%s: no version (add \"version\" to its manifest.json or give --version)" % folder)
    result = []
    map_file = first_existing(folder, [region_id + ".pmtiles", "map.pmtiles"]) or only_match(folder, r".*\.pmtiles$")
    if map_file:
        result.append(Source("map", region_id, version, map_file, region_id + ".pmtiles"))
    places = first_existing(folder, [region_id + "-places.sqlite", "places.sqlite"])
    if places:
        result.append(Source("places", region_id, version, places, region_id + "-places.sqlite"))
    routing = first_existing(folder, [region_id + "-tiles.tar", "routing.tar", "tiles.tar"]) or only_match(folder, r".*tiles\.tar$")
    if routing:
        match = ROUTING_HASHED_RE.match(os.path.basename(routing))
        if match:
            result.append(Source("routing", match.group(1), version, routing, os.path.basename(routing)))
        else:
            result.append(Source("routing", region_id, version, routing, region_id + "-tiles.tar"))
    if not result:
        raise PackError("%s has no map, places or routing file" % folder)
    return result


def explicit_sources(args):
    result = []
    version = args.version
    shared = bool(args.routing and ROUTING_HASHED_RE.match(os.path.basename(args.routing)))
    if args.map or args.places or (args.routing and not shared and not args.routing_group):
        if not args.region_id:
            raise PackError("--region-id is required with --map, --places or --routing")
    if args.region_id:
        check_id(args.region_id)
    if args.map:
        if not version:
            raise PackError("--version is required with explicit files")
        result.append(Source("map", args.region_id, version, args.map, args.region_id + ".pmtiles"))
    if args.places:
        if not version:
            raise PackError("--version is required with explicit files")
        result.append(Source("places", args.region_id, version, args.places, args.region_id + "-places.sqlite"))
    if args.routing:
        if not version:
            raise PackError("--version is required with explicit files")
        # a shared file (germany-<hash>-tiles.tar) names its own group; --region-id is only for the region's own files
        name, rid = routing_name_and_id(args.routing, args.routing_group if shared else (args.routing_group or args.region_id))
        result.append(Source("routing", rid, version, args.routing, name))
    for path in args.chargers or []:
        name = os.path.basename(path)
        if not CHARGER_NAME_RE.match(name):
            raise PackError("charger database name %r is not valid (letters, digits, '.', '-', '_', ends with .sqlite)" % name)
        result.append(Source("chargers", None, version or "", path, name))
    return result


def collect_sources(args):
    sources = []
    for folder in args.region_dir or []:
        sources.extend(region_dir_sources(folder, args.version))
    sources.extend(explicit_sources(args))
    if not sources:
        raise PackError("no sources: give --region-dir, or --map/--places/--routing, or --chargers")
    keys = set()
    names = set()
    for source in sources:
        if not os.path.isfile(source.path):
            raise PackError("file %s does not exist" % source.path)
        key = (source.kind, source.item_id or source.name)
        if key in keys or source.name.lower() in names:
            raise PackError("%s %s is given twice" % (source.kind, source.item_id or source.name))
        keys.add(key)
        names.add(source.name.lower())
    return sources


def find_application_id(start=None):
    """The applicationId of the app, read from app/build.gradle(.kts) next to this tools folder."""
    root = start or os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    for name in ("build.gradle.kts", "build.gradle"):
        path = os.path.join(root, "app", name)
        if os.path.isfile(path):
            with open(path, "r", encoding="utf-8") as handle:
                match = re.search(r"applicationId\s*=?\s*[\"']([A-Za-z0-9_.]+)[\"']", handle.read())
            if match:
                return match.group(1)
    raise PackError("applicationId not found in %s; give --package" % os.path.join(root, "app", "build.gradle.kts"))


def copy_with_hash(src, dst):
    """Copies src to dst and returns (bytes, sha256) computed in the same pass."""
    digest = hashlib.sha256()
    total = 0
    with open(src, "rb") as reader, open(dst, "wb") as writer:
        while True:
            chunk = reader.read(BUFFER)
            if not chunk:
                break
            digest.update(chunk)
            writer.write(chunk)
            total += len(chunk)
    return total, digest.hexdigest()


def part_name(name, index):
    """Name of the part number index (1-based) of a compressed file: <name>.gz.001, .002, ..."""
    return "%s.gz.%03d" % (name, index)


class PartWriter:
    """File-like sink for gzip.GzipFile: splits the stream into <name>.gz.001, .002, ... of exactly part_size bytes (the
    last one shorter) and hashes each part while writing. parts: list of {"file", "bytes", "sha256"} after close()."""

    def __init__(self, folder, name, part_size, plain_size=None):
        self.folder = folder
        self.name = name
        self.part_size = part_size
        # upper bound of what one part can still hold (the compressed stream is at most about the plain size)
        self.plain_size = plain_size
        self.parts = []
        self.paths = []
        self.total = 0
        self._handle = None
        self._digest = None
        self._written = 0

    def writable(self):
        return True

    def _open_next(self):
        index = len(self.parts) + 1
        if index > MAX_PARTS:
            raise PackError("%s needs more than %d parts; use a bigger --part-size" % (self.name, MAX_PARTS))
        free = shutil.disk_usage(self.folder).free
        need = min(self.part_size, self.plain_size or self.part_size) + MARGIN
        if free < need:
            raise PackError("not enough free space in %s for part %d of %s (%d bytes free, %d needed)"
                            % (self.folder, index, self.name, free, need))
        path = os.path.join(self.folder, part_name(self.name, index))
        self.paths.append(path)
        self._handle = open(path, "wb")
        self._digest = hashlib.sha256()
        self._written = 0

    def _close_current(self):
        if self._handle is None:
            return
        self._handle.close()
        self.parts.append({"file": part_name(self.name, len(self.parts) + 1), "bytes": self._written,
                           "sha256": self._digest.hexdigest()})
        self._handle = None

    def write(self, data):
        view = memoryview(data)
        written = len(view)
        while len(view):
            if self._handle is None:
                self._open_next()
            n = min(len(view), self.part_size - self._written)
            chunk = view[:n]
            self._handle.write(chunk)
            self._digest.update(chunk)
            self._written += n
            self.total += n
            view = view[n:]
            if self._written == self.part_size:
                self._close_current()
        return written

    def flush(self):
        if self._handle is not None:
            self._handle.flush()

    def close(self):
        self._close_current()

    def discard(self):
        """Closes and deletes every part written so far."""
        if self._handle is not None:
            self._handle.close()
            self._handle = None
        for path in self.paths:
            try:
                os.remove(path)
            except FileNotFoundError:
                pass
        self.parts = []
        self.paths = []
        self.total = 0


def compress_with_parts(src, folder, name, part_size, level):
    """One pass over src: plain size + SHA-256, and ONE deterministic gzip stream (mtime 0, no file name in the header)
    split into numbered parts. Returns (plain bytes, plain sha256, PartWriter)."""
    digest = hashlib.sha256()
    total = 0
    writer = PartWriter(folder, name, part_size, os.path.getsize(src))
    try:
        with open(src, "rb") as reader:
            with gzip.GzipFile(filename="", mode="wb", compresslevel=level, fileobj=writer, mtime=0) as packed:
                while True:
                    chunk = reader.read(BUFFER)
                    if not chunk:
                        break
                    digest.update(chunk)
                    packed.write(chunk)
                    total += len(chunk)
        writer.close()
    except BaseException:
        writer.discard()
        raise
    return total, digest.hexdigest(), writer


def wants_compression(source, size, compress):
    return compress and (source.kind in COMPRESSED_KINDS or size >= FAT32_LIMIT)


def clean_own_files(pack_dir):
    """--force: removes the files this tool writes in carnav-update (manifest, data files and parts) so no stale part of a
    bigger earlier build stays next to the new pack. Other files are left alone."""
    for entry in os.listdir(pack_dir):
        path = os.path.join(pack_dir, entry)
        if OWN_FILE_RE.match(entry) and os.path.isfile(path) and not os.path.islink(path):
            os.remove(path)


def readme_text(package, items, warnings, created):
    stick_path = "<stick>\\Android\\data\\%s\\files\\%s\\" % (package, PACK_FOLDER)
    compressed = any("transfer" in item for item in items)
    lines = [
        "CarNavigationHelper - Update from USB pack",
        "Created: %s" % created,
        "",
        "1. Copy the folder '%s' (this folder with MANIFEST.json and the files) to the USB stick as:" % PACK_FOLDER,
        "",
        "       %s" % stick_path,
        "",
        "   <stick> is the drive letter of the stick on the PC. The stick must be formatted FAT32 (or exFAT).",
        "   If the folder Android\\data\\%s\\files does not exist on the stick, create it." % package,
        "2. Eject the stick, plug it into the box in the car.",
        "3. In the app: a card 'USB update found' appears on the map, or open Settings -> Offline data -> Import from USB.",
        "   Check the list and tap Import. Nothing is installed before that. The app itself is not updated this way.",
    ]
    if compressed:
        lines.extend([
            "",
            "Compressed files: a compressed file is stored as numbered parts <file>.gz.001, .002, ... Copy all of them;",
            "do not join, rename or unpack them. The app joins and unpacks the parts while it imports and checks every part",
            "(size and SHA-256) and the installed file. Every file in this pack is below 4 GiB, so FAT32 works.",
            "This pack needs an app that knows USB pack format 2: an older app says 'This pack has a format this app does",
            "not know'. Update the app, or build the pack again with --no-compress (only for files below 4 GiB).",
        ])
    lines.extend(["", "Files in this pack:"])
    for item in items:
        lines.append("  %-9s %-24s %-46s %12d bytes  version %s" % (item["kind"], item.get("regionId", ""), item["file"], item["bytes"], item.get("version", "")))
        transfer = item.get("transfer")
        if transfer:
            lines.append("            compressed, %d parts, %d bytes on the stick, %d bytes installed" % (
                len(transfer["parts"]), transfer["bytes"], item["bytes"]))
    if warnings:
        lines.append("")
        lines.append("WARNINGS:")
        lines.extend("  " + w for w in warnings)
    lines.append("")
    return "\n".join(lines)


def build_pack(sources, out_dir, package, force=False, now=None, compress=True, part_size=DEFAULT_PART_SIZE,
               level=DEFAULT_GZIP_LEVEL):
    """Writes <out_dir>/carnav-update and <out_dir>/README.txt. Returns (manifest dict, warnings).

    compress: routing/places/chargers files and any file of FAT32_LIMIT or more become one gzip stream split into parts
    of part_size bytes (formatVersion 2); False writes plain copies only (formatVersion 1)."""
    if not out_dir:
        raise PackError("the output folder is required")
    if compress and (not isinstance(part_size, int) or part_size < 1 or part_size >= FAT32_LIMIT):
        raise PackError("the part size must be at least 1 byte and below 4 GiB")
    if compress and (not isinstance(level, int) or not 1 <= level <= 9):
        raise PackError("the gzip level must be 1 to 9")
    pack_dir = os.path.join(out_dir, PACK_FOLDER)
    if os.path.isdir(pack_dir) and os.listdir(pack_dir) and not force:
        raise PackError("%s is not empty (use --force to replace it)" % pack_dir)
    sizes = {id(s): os.path.getsize(s.path) for s in sources}
    for source in sources:
        size = sizes[id(source)]
        if not wants_compression(source, size, compress) and size >= FAT32_LIMIT:
            raise PackError("%s is %d bytes: a file of 4 GiB or more cannot be put on FAT32 plain (and the app refuses "
                            "plain files of 4 GiB or more); drop --no-compress" % (source.name, size))
        if wants_compression(source, size, compress) and size > MAX_UNPACKED_BYTES:
            raise PackError("%s is %d bytes: more than the app accepts (64 GiB)" % (source.name, size))
    os.makedirs(pack_dir, exist_ok=True)
    if force:
        clean_own_files(pack_dir)
    # plain sizes, plus the gzip overhead of data that does not compress (about 0.03 %) for compressed files; a
    # compressed file that falls back to plain has its parts deleted before the plain copy, so both never coexist
    # (compressed files are only checked part by part while they are written: their compressed size is not known yet)
    packed = [s for s in sources if wants_compression(s, sizes[id(s)], compress)]
    needed = sum(sizes[id(s)] for s in sources if s not in packed) + MARGIN + max([min(part_size, sizes[id(s)]) for s in packed], default=0)
    estimated_parts = sum(-(-sizes[id(s)] // part_size) for s in packed)
    if estimated_parts * MANIFEST_BYTES_PER_PART > MAX_MANIFEST_BYTES:
        raise PackError("about %d parts would make MANIFEST.json bigger than the app accepts (%d bytes); use a bigger "
                        "--part-size" % (estimated_parts, MAX_MANIFEST_BYTES))
    free = shutil.disk_usage(pack_dir).free
    if free < needed:
        raise PackError("not enough free space in %s: %d bytes needed, %d free" % (out_dir, needed, free))
    created = (now or datetime.datetime.now(datetime.timezone.utc)).strftime("%Y-%m-%dT%H:%M:%SZ")
    items = []
    warnings = []
    for source in sorted(sources, key=lambda s: (s.kind, s.item_id or s.name)):
        transfer = None
        if wants_compression(source, sizes[id(source)], compress):
            size, digest, parts = compress_with_parts(source.path, pack_dir, source.name, part_size, level)
            if size >= FAT32_LIMIT or parts.total < size:
                transfer = {"encoding": "gzip", "bytes": parts.total, "parts": parts.parts}
            else:
                # not smaller and fits FAT32 as it is: a plain copy (no "transfer")
                parts.discard()
        if transfer is None:
            size, digest = copy_with_hash(source.path, os.path.join(pack_dir, source.name))
        if size <= 0:
            raise PackError("%s is empty" % source.path)
        if transfer is None and size >= FAT32_LIMIT:
            raise PackError("%s grew to %d bytes while it was read" % (source.path, size))
        item = {"kind": source.kind}
        if source.item_id:
            item["regionId"] = source.item_id
        if source.version:
            item["version"] = source.version
        item.update({"file": source.name, "bytes": size, "sha256": digest})
        if transfer is not None:
            item["transfer"] = transfer
        items.append(item)
    compressed = any("transfer" in item for item in items)
    manifest = {"formatVersion": FORMAT_VERSION if compressed else FORMAT_VERSION_PLAIN, "created": created, "items": items}
    manifest_text = json.dumps(manifest, indent=2) + "\n"
    if len(manifest_text.encode("utf-8")) > MAX_MANIFEST_BYTES:
        raise PackError("MANIFEST.json is %d bytes, more than the app accepts (%d); use a bigger --part-size"
                        % (len(manifest_text.encode("utf-8")), MAX_MANIFEST_BYTES))
    with open(os.path.join(pack_dir, "MANIFEST.json"), "w", encoding="utf-8", newline="\n") as handle:
        handle.write(manifest_text)
    with open(os.path.join(out_dir, "README.txt"), "w", encoding="utf-8", newline="\n") as handle:
        handle.write(readme_text(package, items, warnings, created))
    return manifest, warnings


def make_parser():
    p = argparse.ArgumentParser(description="Build an 'Update from USB' pack (folder carnav-update) for CarNavigationHelper.")
    p.add_argument("--out", required=True, help="output folder (required, no default); gets carnav-update/ and README.txt")
    p.add_argument("--region-dir", action="append", help="region folder with manifest.json and the files (repeatable)")
    p.add_argument("--region-id", help="region id of --map / --places / --routing")
    p.add_argument("--map", help="map file (.pmtiles)")
    p.add_argument("--places", help="address database (.sqlite)")
    p.add_argument("--routing", help="Valhalla tiles .tar")
    p.add_argument("--routing-group", help="routing group id (a routing file shared by several regions)")
    p.add_argument("--chargers", action="append", help="charger database .sqlite (repeatable)")
    p.add_argument("--version", help="version string (same notion as the catalogue); default: manifest.json of the region folder")
    p.add_argument("--package", help="application id (default: read from app/build.gradle.kts)")
    p.add_argument("--force", action="store_true",
                   help="replace a non-empty carnav-update folder (the tool's own files in it are deleted first)")
    p.add_argument("--no-compress", action="store_true",
                   help="plain copies only (USB format 1, also readable by older apps); a file of 4 GiB or more is an error")
    p.add_argument("--part-size", type=int, default=DEFAULT_PART_SIZE // MIB, metavar="MIB",
                   help="size of the parts of a compressed file in MiB, 1 to %d (default %d)" % (MAX_PART_SIZE_MIB, DEFAULT_PART_SIZE // MIB))
    p.add_argument("--gzip-level", type=int, default=DEFAULT_GZIP_LEVEL, metavar="N",
                   help="gzip level 1 to 9 (default %d)" % DEFAULT_GZIP_LEVEL)
    p.add_argument("--skip-routing-check", action="store_true",
                   help="pack a routing file even without highway/main-road tiles (it cannot route beyond a few km)")
    return p


def main(argv=None):
    parser = make_parser()
    args = parser.parse_args(argv)
    if not 1 <= args.part_size <= MAX_PART_SIZE_MIB:
        parser.error("--part-size must be 1 to %d (MiB)" % MAX_PART_SIZE_MIB)
    if not 1 <= args.gzip_level <= 9:
        parser.error("--gzip-level must be 1 to 9")
    try:
        sources = collect_sources(args)
        if not args.skip_routing_check:
            for source in sources:
                if source.kind == "routing":
                    try:
                        print(routing_check.describe(routing_check.check(source.path)), file=sys.stderr)
                    except routing_check.RoutingCheckError as error:
                        raise PackError(str(error))
        package = args.package or find_application_id()
        manifest, warnings = build_pack(sources, args.out, package, force=args.force, compress=not args.no_compress,
                                        part_size=args.part_size * MIB, level=args.gzip_level)
    except PackError as error:
        print("error: %s" % error, file=sys.stderr)
        return 2
    for warning in warnings:
        print("WARNING: " + warning, file=sys.stderr)
    compressed = [i for i in manifest["items"] if "transfer" in i]
    print("Pack written to %s (%d files, %d compressed in %d parts, format %d). Copy '%s' to <stick>\\Android\\data\\%s\\files\\" % (
        os.path.join(args.out, PACK_FOLDER), len(manifest["items"]), len(compressed),
        sum(len(i["transfer"]["parts"]) for i in compressed), manifest["formatVersion"], PACK_FOLDER, package))
    return 0


if __name__ == "__main__":
    sys.exit(main())
