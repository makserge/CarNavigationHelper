#!/usr/bin/env python3
"""Build the "Update from USB" folder for the CarNavigationHelper app (standard library only).

The output is <out>/carnav-update/ in the UNIFIED region layout, the same folders the Home Assistant add-on keeps under
/share/car_media_hub/regions/ (see tools/README_REGION_PACKS.md and DESIGN-unified-region-format.md):

  carnav-update/<regionId>/{manifest.json, files.json, map.pmtiles, routing.tar.gz, places.sqlite.gz, parts...}
  carnav-update/.resources/chargers/{<name>.sqlite, files.json}

Copy it to <stick>\\Android\\data\\<application id>\\files\\carnav-update\\ (the exact path is in <out>/README.txt). The
same folders can be copied between the HA share and the stick directly; there is no MANIFEST.json any more.
In the app: Settings -> Offline data -> Import from USB.

Sources (any mix, at least one):
  --regions-root DIR [--region ID ...]  a HA share / PC folder in the unified layout: stored files are COPIED byte for
                       byte (and verified); a stored part bigger than 4 GiB - 1 is re-cut; plain files in it are stored.
  --region-dir DIR     one region folder (unified, or plain: manifest.json + map.pmtiles|<id>.pmtiles, places.sqlite,
                       routing.tar|tiles.tar|<id>-tiles.tar|<group>-<hash>-tiles.tar). The folder name is the region id.
  --map/--places/--routing FILE  explicit files of one region, with --region-id (and --version)
  --routing-group ID   routingGroup of the routing file (several regions share it; it lives in ONE folder)
  --chargers FILE      a charger database (repeatable) -> .resources/chargers/

Routing and places are stored as gzip (one stream, level 6, deterministic), maps and chargers as they are; gzip is dropped
when it saves less than 5 %. A stored object of at most 4 GiB - 1 is one file, a bigger one is cut into numbered parts
<name>.001, .002, ... of --part-size MiB (default 2048), so FAT32 works. --no-compress stores everything as it is; a file of
4 GiB or more is then an error. The finished folder is re-read (part hashes, whole stream, unpacked sha256) before the
tool reports success.
"""
import argparse
import datetime
import json
import os
import re
import shutil
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import region_layout as layout  # noqa: E402
import routing_check  # noqa: E402

PACK_FOLDER = "carnav-update"
FAT32_LIMIT = layout.FAT32_MAX + 1
MARGIN = layout.SAFETY_MARGIN
ID_RE = layout.REGION_ID_RE
CHARGER_NAME_RE = layout.CHARGER_NAME_RE
MIB = layout.MIB
DEFAULT_PART_SIZE = layout.PART_SIZE
MAX_PART_SIZE_MIB = layout.MAX_PART_MIB
DEFAULT_GZIP_LEVEL = layout.DEFAULT_LEVEL
ROUTING_HASHED_RE = layout.GROUP_NAME_RE
MAX_ITEMS = 64


class PackError(Exception):
    """A problem the user can fix (bad argument, missing file)."""


class RegionJob:
    """One region folder to write: manifest, plain files to store, stored objects to copy."""

    def __init__(self, region_id, manifest, routing_only=False):
        self.id = region_id
        self.manifest = manifest          # dict, written as manifest.json
        self.manifest_path = None         # copy this file byte for byte when the manifest is not changed
        self.plain = {}                   # kind -> path
        self.stored = {}                  # plain name -> (source folder, entry)
        self.routing_only = routing_only

    def has(self, kind):
        return kind in self.plain or layout.PLAIN_NAMES[kind] in self.stored

    def kinds(self):
        return [k for k in layout.PLAIN_NAMES if self.has(k)]


def check_id(value, what="region id"):
    if not isinstance(value, str) or not ID_RE.match(value):
        raise PackError("%s %r is not valid (lower case letters, digits, '-' and '_', 2 to 41 characters)" % (what, value))
    return value


def _manifest_of(folder):
    try:
        return layout.read_manifest(folder)
    except layout.LayoutError as error:
        raise PackError(str(error))


def _first(folder, names):
    for name in names:
        path = os.path.join(folder, name)
        if os.path.isfile(path) and not os.path.islink(path):
            return path
    return None


def _only(folder, pattern):
    found = sorted(n for n in os.listdir(folder) if re.match(pattern, n) and os.path.isfile(os.path.join(folder, n)))
    return os.path.join(folder, found[0]) if len(found) == 1 else None


def job_from_folder(folder, region_id, version_arg=None, routing_group=None):
    """A RegionJob from a region folder: unified entries first, then plain files (fixed names, legacy aliases)."""
    manifest = _manifest_of(folder)
    original = manifest is not None
    data = dict(manifest or {})
    try:
        entries, problems = layout.read_descriptor(folder)
    except layout.LayoutError as error:
        raise PackError(str(error))
    if problems:
        raise PackError("%s: files.json has bad entries: %s" % (folder, "; ".join(sorted(problems.values()))))
    job = RegionJob(region_id, data)
    for name, entry in entries.items():
        job.stored[name] = (folder, entry)
    # plain files: those the descriptor does not store as the identity object itself
    for kind, name in layout.PLAIN_NAMES.items():
        if name in job.stored:
            e = job.stored[name][1]
            if not (e["storage"]["encoding"] == "gzip" and os.path.isfile(os.path.join(folder, name))):
                continue
            del job.stored[name]  # leftover plain next to a gzip entry: store the plain file again
        path = os.path.join(folder, name)
        if os.path.isfile(path) and not os.path.islink(path):
            job.plain[kind] = path
    if not job.has("map"):
        path = _first(folder, [region_id + ".pmtiles"]) or _only(folder, r".*\.pmtiles$")
        if path:
            job.plain["map"] = path
    if not job.has("places"):
        path = _first(folder, [region_id + "-places.sqlite"])
        if path:
            job.plain["places"] = path
    if not job.has("routing"):
        path = _first(folder, [region_id + "-tiles.tar", "tiles.tar"]) or _only(folder, r".*tiles\.tar$")
        if path:
            match = ROUTING_HASHED_RE.match(os.path.basename(path))
            if match and not routing_group and not data.get("routingGroup"):
                data["routingGroup"] = match.group(1)
            job.plain["routing"] = path
    if routing_group:
        data["routingGroup"] = routing_group
    if not job.kinds():
        raise PackError("%s has no map, places or routing file" % folder)
    version = version_arg or data.get("version")
    if isinstance(version, (int, float)) and not isinstance(version, bool):
        version = str(version)
    if not version and not entries:
        raise PackError("%s: no version (add \"version\" to its manifest.json or give --version)" % folder)
    if version:
        data["version"] = str(version).strip()
    data.setdefault("id", region_id)
    data.setdefault("name", {"de": region_id, "en": region_id})
    unchanged = original and not version_arg and not routing_group and data == manifest
    if unchanged:
        job.manifest_path = os.path.join(folder, "manifest.json")
    return job


def explicit_job(args):
    if not (args.map or args.places or args.routing):
        return None
    group = args.routing_group
    shared = bool(args.routing and ROUTING_HASHED_RE.match(os.path.basename(args.routing)))
    if shared and not group:
        group = ROUTING_HASHED_RE.match(os.path.basename(args.routing)).group(1)
    region_id = args.region_id or (group if args.routing and not args.map and not args.places else None)
    if not region_id:
        raise PackError("--region-id is required with --map, --places or --routing")
    check_id(region_id)
    if not args.version:
        raise PackError("--version is required with explicit files")
    manifest = {"id": region_id, "name": {"de": region_id, "en": region_id}, "version": args.version}
    if group:
        check_id(group, "routing group")
        manifest["routingGroup"] = group
    job = RegionJob(region_id, manifest)
    for kind, path in (("map", args.map), ("places", args.places), ("routing", args.routing)):
        if path:
            job.plain[kind] = path
    return job


def collect(args):
    """(jobs, charger paths). Adds the routing provider folders of member regions (--with-routing-provider)."""
    jobs = []
    for folder in args.region_dir or []:
        if not os.path.isdir(folder):
            raise PackError("region folder %s does not exist" % folder)
        jobs.append(job_from_folder(folder, check_id(os.path.basename(os.path.normpath(folder))), args.version,
                                    args.routing_group if len(args.region_dir) == 1 and not args.routing else None))
    root = args.regions_root
    if root:
        if not os.path.isdir(root):
            raise PackError("regions root %s does not exist" % root)
        wanted = list(args.region or [])
        for rid in wanted:
            check_id(rid)
        folders = dict(layout.region_folders(root))
        for rid in wanted:
            if rid not in folders:
                raise PackError("region %s is not in %s" % (rid, root))
        for rid, path in sorted(folders.items()):
            if wanted and rid not in wanted:
                continue
            try:
                jobs.append(job_from_folder(path, rid, args.version))
            except PackError as error:
                if wanted:
                    raise
                print("skipped %s: %s" % (rid, error), file=sys.stderr)
    elif args.region:
        raise PackError("--region needs --regions-root")
    explicit = explicit_job(args)
    if explicit:
        jobs.append(explicit)
    chargers = list(args.chargers or [])
    for path in chargers:
        if not CHARGER_NAME_RE.match(os.path.basename(path)):
            raise PackError("charger database name %r is not valid (letters, digits, '.', '-', '_', ends with .sqlite)"
                            % os.path.basename(path))
        if not os.path.isfile(path):
            raise PackError("file %s does not exist" % path)
    if not jobs and not chargers:
        raise PackError("no sources: give --regions-root, --region-dir, --map/--places/--routing or --chargers")
    seen = set()
    for job in jobs:
        if job.id in seen:
            raise PackError("region %s is given twice" % job.id)
        seen.add(job.id)
        for path in job.plain.values():
            if not os.path.isfile(path):
                raise PackError("file %s does not exist" % path)
    if args.with_routing_provider and root:
        _add_providers(jobs, root)
    _check_groups(jobs)
    if len(jobs) + len(chargers) > MAX_ITEMS * 3:
        raise PackError("too many regions for one stick folder")
    return jobs, chargers


def _add_providers(jobs, root):
    """A member region (routingGroup G, no routing of its own) needs the provider's folder: add it routing-only."""
    have = {j.id for j in jobs}
    providers = layout.routing_providers(root)
    for job in list(jobs):
        group = job.manifest.get("routingGroup")
        if not group or job.has("routing") or any(j.manifest.get("routingGroup") == group and j.has("routing") for j in jobs):
            continue
        ids = providers.get(group)
        if not ids:
            print("WARNING: region %s uses routing group %s but %s has no provider folder; the stick will have no routing "
                  "for it" % (job.id, group, root), file=sys.stderr)
            continue
        pid = ids[0]
        if pid in have:
            continue
        path = os.path.join(root, pid)
        entries, _ = layout.read_descriptor(path)
        manifest = _manifest_of(path) or {}
        provider = RegionJob(pid, manifest, routing_only=True)
        provider.manifest_path = os.path.join(path, "manifest.json")
        provider.stored["routing.tar"] = (path, entries["routing.tar"])
        jobs.append(provider)
        have.add(pid)


def _check_groups(jobs):
    owners = {}
    for job in jobs:
        group = job.manifest.get("routingGroup")
        if group and job.has("routing"):
            if group in owners:
                raise PackError("routing group %s: both %s and %s carry its routing file (only one folder may)"
                                % (group, owners[group], job.id))
            owners[group] = job.id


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


def clean_own_files(pack_dir):
    """--force: deletes what this layout owns in carnav-update: region folders (with manifest.json or files.json),
    .resources and an old MANIFEST.json. Everything else stays."""
    for entry in os.listdir(pack_dir):
        path = os.path.join(pack_dir, entry)
        if os.path.islink(path):
            continue
        if entry == layout.RESOURCES and os.path.isdir(path):
            shutil.rmtree(path)
        elif entry == "MANIFEST.json" and os.path.isfile(path):
            os.remove(path)
        elif ID_RE.match(entry) and os.path.isdir(path) and any(
                os.path.isfile(os.path.join(path, n)) for n in ("manifest.json", "files.json")):
            shutil.rmtree(path)


def installed_routing_names(jobs, entries_by_job):
    """{installed file name: region id} of the routing files; raises PackError on a clash of different files."""
    names = {}
    for job in jobs:
        entry = entries_by_job.get(job.id, {}).get("routing.tar")
        if not entry:
            continue
        group = job.manifest.get("routingGroup")
        name = layout.grouped_routing_name(group, entry["sha256"]) if group else job.id + "-tiles.tar"
        if name in names:
            raise PackError("installed name %s is used twice (%s and %s)" % (name, names[name], job.id))
        names[name] = job.id
    return names


def readme_text(package, rows, warnings, created):
    stick_path = "<stick>\\Android\\data\\%s\\files\\%s\\" % (package, PACK_FOLDER)
    lines = [
        "CarNavigationHelper - Update from USB",
        "Created: %s" % created,
        "",
        "1. Copy the contents of the folder '%s' (region folders such as oberpfalz\\, and .resources if present) to the stick:" % PACK_FOLDER,
        "",
        "       %s" % stick_path,
        "",
        "   <stick> is the drive letter of the stick on the PC. FAT32 and exFAT both work: no file is 4 GiB or bigger.",
        "   If the folder Android\\data\\%s\\files does not exist on the stick, create it." % package,
        "2. Eject the stick, plug it into the box in the car.",
        "3. In the app: a card 'USB update found' appears on the map, or open Settings -> Offline data -> Import from USB.",
        "   Check the list and tap Import. Nothing is installed before that. The app itself is not updated this way.",
        "",
        "This is the same folder layout as /share/car_media_hub/regions on Home Assistant: you can copy region folders",
        "between the HA share and the stick (both ways) with Explorer or cp -r. Copy a region folder completely (every",
        "file, files.json last). Do not rename, join or unpack the files: a '.gz' file is a gzip stream, '.001', '.002'",
        "are parts of one file. Recovery by hand:  cat routing.tar.gz.* | gunzip > routing.tar",
        "",
        "Files in this pack (plain = the installed file):",
    ]
    for row in rows:
        lines.append("  %-18s %-12s %12d bytes plain, %12d stored (%s, %d file%s)" % (
            row["region"], row["name"], row["bytes"], row["stored_bytes"], row["encoding"], row["parts"],
            "" if row["parts"] == 1 else "s"))
    if warnings:
        lines.extend(["", "WARNINGS:"] + ["  " + w for w in warnings])
    lines.append("")
    return "\n".join(lines)


def build_pack(jobs, chargers, out_dir, package, force=False, now=None, compress=True, part_size=DEFAULT_PART_SIZE,
               level=DEFAULT_GZIP_LEVEL, fat32_max=layout.FAT32_MAX, min_compress=None):
    """Writes <out_dir>/carnav-update and <out_dir>/README.txt. Returns (rows, warnings); every row describes one file."""
    if not out_dir:
        raise PackError("the output folder is required")
    if min_compress is None:
        min_compress = layout.MIN_COMPRESS
    if not isinstance(part_size, int) or not 1 <= part_size <= fat32_max:
        raise PackError("the part size must be at least 1 byte and below 4 GiB")
    if not isinstance(level, int) or not 1 <= level <= 9:
        raise PackError("the gzip level must be 1 to 9")
    pack_dir = os.path.join(out_dir, PACK_FOLDER)
    if os.path.isdir(pack_dir) and os.listdir(pack_dir) and force:
        clean_own_files(pack_dir)
    # refuse before writing anything
    for job in jobs:
        if os.path.exists(os.path.join(pack_dir, job.id)):
            raise PackError("%s already exists (use --force to replace the tool's folders)" % os.path.join(pack_dir, job.id))
    if chargers and os.path.exists(os.path.join(pack_dir, layout.CHARGERS_DIR)):
        raise PackError("%s already exists (use --force)" % os.path.join(pack_dir, layout.CHARGERS_DIR))
    needed = MARGIN
    for job in jobs:
        for kind, path in job.plain.items():
            size = os.path.getsize(path)
            if not compress and size > fat32_max:
                raise PackError("%s is %d bytes: a file of 4 GiB or more cannot be put on FAT32 as it is; drop --no-compress"
                                % (path, size))
            if size > layout.MAX_UNPACKED_BYTES:
                raise PackError("%s is %d bytes: more than the app accepts (64 GiB)" % (path, size))
            if not compress or kind == "map":
                needed += size
        needed += sum(e["storage"]["bytes"] for _f, e in job.stored.values())
    for path in chargers:
        needed += os.path.getsize(path)
    os.makedirs(pack_dir, exist_ok=True)
    free = shutil.disk_usage(pack_dir).free
    if free < needed:
        raise PackError("not enough free space in %s: %d bytes needed, %d free" % (out_dir, needed, free))
    created = (now or datetime.datetime.now(datetime.timezone.utc)).strftime("%Y-%m-%dT%H:%M:%SZ")
    written = []
    rows, warnings = [], []
    entries_by_job = {}
    try:
        for job in sorted(jobs, key=lambda j: j.id):
            folder = os.path.join(pack_dir, job.id)
            os.makedirs(folder)
            written.append(folder)
            if job.manifest_path:
                shutil.copyfile(job.manifest_path, os.path.join(folder, "manifest.json"))
            else:
                with open(os.path.join(folder, "manifest.json"), "w", encoding="utf-8", newline="\n") as handle:
                    handle.write(json.dumps(job.manifest, indent=2, ensure_ascii=False) + "\n")
            entries = {}
            for name, (src_folder, entry) in sorted(job.stored.items()):
                new = layout.copy_stored(src_folder, name, entry, folder, part_size, fat32_max)
                if not compress and new["storage"]["encoding"] == "gzip":
                    warnings.append("%s/%s was already compressed and is copied as it is" % (job.id, name))
                entries[name] = new
            for kind, path in sorted(job.plain.items()):
                entries[layout.PLAIN_NAMES[kind]] = layout.store_file(
                    path, folder, kind, part_size=part_size, level=level, compress=compress, fat32_max=fat32_max,
                    min_compress=min_compress, update_descriptor=False)
            entries_by_job[job.id] = entries
        installed_routing_names(jobs, entries_by_job)
        for job in sorted(jobs, key=lambda j: j.id):
            layout.write_descriptor(os.path.join(pack_dir, job.id), entries_by_job[job.id], created)  # LAST
            for name, e in sorted(entries_by_job[job.id].items()):
                rows.append({"region": job.id, "name": name, "bytes": e["bytes"], "stored_bytes": e["storage"]["bytes"],
                             "encoding": e["storage"]["encoding"], "parts": len(e["storage"]["parts"])})
        if chargers:
            cdir = os.path.join(pack_dir, layout.CHARGERS_DIR)
            os.makedirs(cdir)
            written.append(cdir)
            centries = {}
            for path in sorted(chargers):
                name = os.path.basename(path)
                centries[name] = layout.store_file(path, cdir, "chargers", plain_name=name, part_size=part_size,
                                                   compress=False, fat32_max=fat32_max, update_descriptor=False)
                e = centries[name]
                rows.append({"region": "chargers", "name": name, "bytes": e["bytes"], "stored_bytes": e["storage"]["bytes"],
                             "encoding": "identity", "parts": len(e["storage"]["parts"])})
            layout.write_descriptor(cdir, centries, created)
        problems = []
        for job in jobs:
            problems.extend("%s: %s" % (job.id, p) for p in layout.verify_folder(os.path.join(pack_dir, job.id), False, fat32_max))
        if chargers:
            problems.extend("chargers: %s" % p for p in layout.verify_folder(os.path.join(pack_dir, layout.CHARGERS_DIR), True, fat32_max))
        if problems:
            raise PackError("the written folder failed verification: " + "; ".join(problems))
    except BaseException:
        for folder in written:
            shutil.rmtree(folder, ignore_errors=True)
        raise
    with open(os.path.join(out_dir, "README.txt"), "w", encoding="utf-8", newline="\n") as handle:
        handle.write(readme_text(package, rows, warnings, created))
    return rows, warnings


def make_parser():
    p = argparse.ArgumentParser(description="Build an 'Update from USB' folder (carnav-update, unified region layout).")
    p.add_argument("--out", required=True, help="output folder (required, no default); gets carnav-update/ and README.txt")
    p.add_argument("--regions-root", help="a folder in the unified layout (HA share, PC copy); all regions unless --region")
    p.add_argument("--region", action="append", help="region id inside --regions-root (repeatable)")
    p.add_argument("--region-dir", action="append", help="one region folder, unified or plain (repeatable)")
    p.add_argument("--region-id", help="region id of --map / --places / --routing")
    p.add_argument("--map", help="map file (.pmtiles)")
    p.add_argument("--places", help="address database (.sqlite)")
    p.add_argument("--routing", help="Valhalla tiles .tar")
    p.add_argument("--routing-group", help="routing group (a routing file shared by several regions)")
    p.add_argument("--chargers", action="append", help="charger database .sqlite (repeatable)")
    p.add_argument("--version", help="version string; default: manifest.json of the region folder")
    p.add_argument("--package", help="application id (default: read from app/build.gradle.kts)")
    p.add_argument("--force", action="store_true",
                   help="replace the tool's folders in an existing carnav-update (region folders, .resources, MANIFEST.json)")
    p.add_argument("--no-compress", action="store_true",
                   help="store files as they are (no gzip); a file of 4 GiB or more is an error")
    p.add_argument("--part-size", type=int, default=DEFAULT_PART_SIZE // MIB, metavar="MIB",
                   help="size of the parts of a stored object bigger than 4 GiB - 1, in MiB, 1 to %d (default %d)"
                        % (MAX_PART_SIZE_MIB, DEFAULT_PART_SIZE // MIB))
    p.add_argument("--gzip-level", type=int, default=DEFAULT_GZIP_LEVEL, metavar="N",
                   help="gzip level 1 to 9 (default %d)" % DEFAULT_GZIP_LEVEL)
    p.add_argument("--with-routing-provider", action=argparse.BooleanOptionalAction, default=True,
                   help="add the folder that holds the shared routing file of a member region (default on)")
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
        jobs, chargers = collect(args)
        if not args.skip_routing_check:
            for job in jobs:
                if "routing" in job.plain:
                    try:
                        print(routing_check.describe(routing_check.check(job.plain["routing"])), file=sys.stderr)
                    except routing_check.RoutingCheckError as error:
                        raise PackError(str(error))
        package = args.package or find_application_id()
        rows, warnings = build_pack(jobs, chargers, args.out, package, force=args.force, compress=not args.no_compress,
                                    part_size=args.part_size * MIB, level=args.gzip_level)
    except (PackError, layout.LayoutError) as error:
        print("error: %s" % error, file=sys.stderr)
        return 2
    for warning in warnings:
        print("WARNING: " + warning, file=sys.stderr)
    print("Folder written to %s (%d files in %d region folders, verified). Copy its contents to "
          "<stick>\\Android\\data\\%s\\files\\%s\\" % (os.path.join(args.out, PACK_FOLDER), len(rows),
                                                      len(jobs), package, PACK_FOLDER))
    return 0


if __name__ == "__main__":
    sys.exit(main())
