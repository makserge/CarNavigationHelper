#!/usr/bin/env python3
"""Unified region folder layout (HA regions/ == USB carnav-update/), standard library only.

Library used by make_usb_pack.py, and a small CLI:

  python tools/region_layout.py verify  <root> [--region ID]
  python tools/region_layout.py convert <root> [--region ID] [--dry-run] [--keep-plain] [--part-size MIB]

<root>/<regionId>/{manifest.json, files.json, map.pmtiles, routing.tar.gz, places.sqlite.gz, ... parts}; chargers in
<root>/.resources/chargers/. Contract: DESIGN-unified-region-format.md sections 1, 2, 5. A stored object of at most
FAT32_MAX bytes is one file, a bigger one is cut into numbered parts <stored name>.001, .002, ...; files.json (layout 1)
describes every file (plain size + sha256, and how it is stored) and is written LAST and atomically.
Manual recovery of a split gzip object:  cat routing.tar.gz.* | gunzip > routing.tar

`convert` is for a folder that no running add-on serves (a PC copy, a stick, the share with the add-on stopped): it turns
plain files into stored form with the algorithm of the add-on's store worker and deletes a plain file only after the
stored object was re-read and its unpacked sha256 matched.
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
import uuid
import zlib

MIB = 1024 * 1024
FAT32_MAX = 4 * 1024 * MIB - 1            # largest file on FAT32
PART_SIZE = 2048 * MIB                    # default part size
MIN_PART_MIB, MAX_PART_MIB = 1, 4095
MAX_PARTS = 999
MAX_UNPACKED_BYTES = 64 * 1024 * MIB
MAX_CHARGER_BYTES = 512 * MIB
MAX_DESCRIPTOR_BYTES = 1 * MIB
WORTH = 0.95                              # gzip is kept only when stored <= 95 % of plain
MIN_COMPRESS = 1 * MIB                    # smaller files are stored identity
DEFAULT_LEVEL = 6
SAFETY_MARGIN = 64 * MIB
BUFFER = 1024 * 1024
LAYOUT = 1
RESOURCES = ".resources"
CHARGERS_DIR = os.path.join(RESOURCES, "chargers")
PLAIN_NAMES = {"map": "map.pmtiles", "routing": "routing.tar", "places": "places.sqlite"}
KIND_OF_NAME = {v: k for k, v in PLAIN_NAMES.items()}
REGION_ID_RE = re.compile(r"^[a-z0-9][a-z0-9_-]{1,40}$")
CHARGER_NAME_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,79}\.sqlite$")
SHA_RE = re.compile(r"^[0-9a-f]{64}$")
PART_RE = re.compile(r"\.([0-9]{3})$")
GROUP_NAME_RE = re.compile(r"^([a-z0-9][a-z0-9_-]{1,40})-([0-9a-f]{8,64})-tiles\.tar$")
WRITER = "tools/region_layout.py"


class LayoutError(Exception):
    """A problem with a folder, a descriptor or an argument (text is meant for the user)."""


# ------------------------------------------------------------------ names and descriptor

def stored_name(plain_name, encoding):
    return plain_name + ".gz" if encoding == "gzip" else plain_name


def part_file_names(stored, count):
    return [stored] if count == 1 else ["%s.%03d" % (stored, i) for i in range(1, count + 1)]


def _int(value):
    return isinstance(value, int) and not isinstance(value, bool)


def _sha(value):
    return isinstance(value, str) and SHA_RE.match(value) is not None


def validate_entry(name, entry, chargers=False, fat32_max=FAT32_MAX):
    """Returns a normalised copy of one files.json entry or raises LayoutError (the text names the problem)."""
    if chargers:
        if not CHARGER_NAME_RE.match(name):
            raise LayoutError("%s: not a valid charger database name" % name)
        kind, limit = "chargers", MAX_CHARGER_BYTES
    else:
        kind, limit = KIND_OF_NAME.get(name), MAX_UNPACKED_BYTES
        if kind is None:
            raise LayoutError("%s: not a file name of the layout" % name)
    if not isinstance(entry, dict):
        raise LayoutError("%s: entry is not an object" % name)
    if entry.get("kind") != kind:
        raise LayoutError("%s: kind must be %r" % (name, kind))
    if not _int(entry.get("bytes")) or not 1 <= entry["bytes"] <= limit:
        raise LayoutError("%s: bytes missing or out of range" % name)
    if not _sha(entry.get("sha256")):
        raise LayoutError("%s: sha256 is not 64 lower-case hex digits" % name)
    storage = entry.get("storage")
    if not isinstance(storage, dict):
        raise LayoutError("%s: storage missing" % name)
    encoding = storage.get("encoding")
    if encoding not in ("gzip", "identity"):
        raise LayoutError("%s: unknown encoding %r" % (name, encoding))
    if chargers and encoding != "identity":
        raise LayoutError("%s: chargers are stored identity" % name)
    stored = stored_name(name, encoding)
    raw_parts = storage.get("parts")
    if not isinstance(raw_parts, list) or not 1 <= len(raw_parts) <= MAX_PARTS:
        raise LayoutError("%s: parts must hold 1 to %d entries" % (name, MAX_PARTS))
    expected = part_file_names(stored, len(raw_parts))
    parts, total = [], 0
    for want, raw in zip(expected, raw_parts):
        if not isinstance(raw, dict) or raw.get("file") != want:
            raise LayoutError("%s: part file name must be %s" % (name, want))
        if not _int(raw.get("bytes")) or not 1 <= raw["bytes"] <= fat32_max or not _sha(raw.get("sha256")):
            raise LayoutError("%s: bad size or sha256 of part %s" % (name, want))
        total += raw["bytes"]
        parts.append({"file": want, "bytes": raw["bytes"], "sha256": raw["sha256"]})
    if storage.get("bytes") != total or not _sha(storage.get("sha256")):
        raise LayoutError("%s: storage bytes must be the sum of the parts and storage sha256 valid" % name)
    if encoding == "identity" and (total != entry["bytes"] or storage["sha256"] != entry["sha256"]):
        raise LayoutError("%s: identity storage must equal the plain file" % name)
    return {"kind": kind, "bytes": entry["bytes"], "sha256": entry["sha256"],
            "storage": {"encoding": encoding, "bytes": total, "sha256": storage["sha256"], "parts": parts}}


def parse_descriptor(data, chargers=False, fat32_max=FAT32_MAX):
    """(entries, problems) of a decoded files.json. A bad entry only lands in problems (name -> text).
    A cache of the old add-on (no "layout") gives ({}, {}); another layout number raises LayoutError."""
    if not isinstance(data, dict):
        raise LayoutError("files.json is not an object")
    if "layout" not in data:
        return {}, {}
    if data.get("layout") != LAYOUT or not _int(data.get("layout")):
        raise LayoutError("files.json has layout %r: update this tool/app" % (data.get("layout"),))
    files = data.get("files")
    if not isinstance(files, dict):
        raise LayoutError("files.json: files is not an object")
    entries, problems = {}, {}
    for name, entry in files.items():
        try:
            entries[name] = validate_entry(name, entry, chargers, fat32_max)
        except LayoutError as error:
            problems[name] = str(error)
    return entries, problems


def read_descriptor(folder, chargers=False, fat32_max=FAT32_MAX):
    """(entries, problems) of <folder>/files.json; ({}, {}) when it is missing or an old cache."""
    path = os.path.join(folder, "files.json")
    try:
        st = os.lstat(path)
    except FileNotFoundError:
        return {}, {}
    if not os.path.isfile(path) or os.path.islink(path) or st.st_size > MAX_DESCRIPTOR_BYTES:
        raise LayoutError("%s is not a regular file of at most 1 MiB" % path)
    try:
        with open(path, "r", encoding="utf-8-sig") as handle:
            data = json.load(handle)
    except (OSError, ValueError) as error:
        raise LayoutError("%s cannot be read: %s" % (path, error))
    return parse_descriptor(data, chargers, fat32_max)


def write_descriptor(folder, entries, created=None, writer=WRITER):
    """Atomic: temp file + fsync + rename. Entries are written sorted by name."""
    created = created or datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    text = json.dumps({"layout": LAYOUT, "created": created, "writer": writer,
                       "files": {k: entries[k] for k in sorted(entries)}}, indent=2) + "\n"
    path = os.path.join(folder, "files.json")
    tmp = os.path.join(folder, ".files.json.%s.tmp" % uuid.uuid4().hex[:8])
    with open(tmp, "w", encoding="utf-8", newline="\n") as handle:
        handle.write(text)
        handle.flush()
        os.fsync(handle.fileno())
    os.replace(tmp, path)


def stored_files(entry):
    return [p["file"] for p in entry["storage"]["parts"]]


# ------------------------------------------------------------------ writing stored objects

def _free(folder):
    return shutil.disk_usage(folder).free


class PartWriter:
    """File-like sink: cuts the stream into temp parts of part_size, hashes each part and the whole stream.
    finish() renames them to their final names (one file when the stream fits fat32_max, else numbered parts).
    Fed by gzip.GzipFile or by raw copies. discard() removes the temps."""

    def __init__(self, folder, stored, part_size=PART_SIZE, fat32_max=FAT32_MAX, size_hint=None):
        if not 1 <= part_size <= fat32_max:
            raise LayoutError("part size must be 1 byte to FAT32_MAX")
        self.folder, self.stored, self.part_size, self.fat32_max = folder, stored, part_size, fat32_max
        self.size_hint = size_hint
        self.tag = uuid.uuid4().hex[:8]
        self.temps, self.sizes, self.shas = [], [], []
        self.total = 0
        self.whole = hashlib.sha256()
        self._handle = self._digest = None
        self._written = 0

    def _temp(self, index):
        return os.path.join(self.folder, ".store-%s.%03d.part" % (self.tag, index))

    def writable(self):
        return True

    def _open(self):
        if len(self.temps) >= MAX_PARTS:
            raise LayoutError("%s needs more than %d parts; use a bigger part size" % (self.stored, MAX_PARTS))
        need = min(self.part_size, self.size_hint or self.part_size) + SAFETY_MARGIN
        if _free(self.folder) < need:
            raise LayoutError("not enough free space in %s for %s (%d bytes needed)" % (self.folder, self.stored, need))
        path = self._temp(len(self.temps) + 1)
        self._handle = open(path, "xb")
        self.temps.append(path)
        self._digest = hashlib.sha256()
        self._written = 0

    def _close_part(self):
        if self._handle is None:
            return
        self._handle.flush()
        os.fsync(self._handle.fileno())
        self._handle.close()
        self._handle = None
        self.sizes.append(self._written)
        self.shas.append(self._digest.hexdigest())

    def write(self, data):
        view = memoryview(data)
        count = len(view)
        while len(view):
            if self._handle is None:
                self._open()
            n = min(len(view), self.part_size - self._written)
            chunk = view[:n]
            self._handle.write(chunk)
            self._digest.update(chunk)
            self.whole.update(chunk)
            self._written += n
            self.total += n
            view = view[n:]
            if self._written == self.part_size:
                self._close_part()
        return count

    def flush(self):
        if self._handle is not None:
            self._handle.flush()

    def discard(self):
        if self._handle is not None:
            self._handle.close()
            self._handle = None
        for path in self.temps:
            try:
                os.remove(path)
            except FileNotFoundError:
                pass
        self.temps, self.sizes, self.shas = [], [], []
        self.total = 0

    def finish(self):
        """Closes, merges a stream that fits one file, renames. Returns the storage dict of the descriptor."""
        self._close_part()
        if self.total <= 0:
            self.discard()
            raise LayoutError("%s is empty" % self.stored)
        if len(self.temps) > 1 and self.total <= self.fat32_max:
            self._merge()
        names = part_file_names(self.stored, len(self.temps))
        parts = []
        for temp, name, size, sha in zip(self.temps, names, self.sizes, self.shas):
            os.replace(temp, os.path.join(self.folder, name))
            parts.append({"file": name, "bytes": size, "sha256": sha})
        self.temps = []
        return {"bytes": self.total, "sha256": self.whole.hexdigest(), "parts": parts}

    def _merge(self):
        digest = hashlib.sha256()
        target = self._temp(1)
        merged = target + ".merge"
        with open(merged, "xb") as out:
            for temp in self.temps:
                with open(temp, "rb") as handle:
                    for chunk in iter(lambda: handle.read(BUFFER), b""):
                        digest.update(chunk)
                        out.write(chunk)
            out.flush()
            os.fsync(out.fileno())
        for temp in self.temps:
            os.remove(temp)
        os.replace(merged, target)
        self.temps, self.sizes, self.shas = [target], [self.total], [digest.hexdigest()]


def _sha_and_size(path):
    digest, total = hashlib.sha256(), 0
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(BUFFER), b""):
            digest.update(chunk)
            total += len(chunk)
    return total, digest.hexdigest()


def _regular(path):
    try:
        st = os.lstat(path)
    except FileNotFoundError:
        raise LayoutError("%s does not exist" % path)
    if not os.path.isfile(path) or os.path.islink(path):
        raise LayoutError("%s is not a regular file" % path)
    return st


def _write_identity(src, folder, stored, part_size, fat32_max):
    writer = PartWriter(folder, stored, part_size, fat32_max, os.path.getsize(src))
    try:
        with open(src, "rb") as handle:
            for chunk in iter(lambda: handle.read(BUFFER), b""):
                writer.write(chunk)
        return writer.finish()
    except BaseException:
        writer.discard()
        raise


def _write_gzip(src, folder, stored, part_size, fat32_max, level, expect_bytes, expect_sha):
    writer = PartWriter(folder, stored, part_size, fat32_max, os.path.getsize(src))
    digest, total = hashlib.sha256(), 0
    try:
        with open(src, "rb") as handle:
            with gzip.GzipFile(filename="", mode="wb", compresslevel=level, fileobj=writer, mtime=0) as packed:
                for chunk in iter(lambda: handle.read(BUFFER), b""):
                    digest.update(chunk)
                    total += len(chunk)
                    packed.write(chunk)
        if total != expect_bytes or digest.hexdigest() != expect_sha:
            raise LayoutError("%s changed while it was compressed" % src)
        if writer.total > WORTH * total:
            writer.discard()
            return None
        return writer.finish()
    except BaseException:
        writer.discard()
        raise


def _write_stream_copy(paths, folder, stored, part_size, fat32_max):
    """Re-cuts already stored bytes (the concatenation of paths) into a fresh object; the stream bytes stay the same."""
    writer = PartWriter(folder, stored, part_size, fat32_max, sum(os.path.getsize(p) for p in paths))
    try:
        for path in paths:
            with open(path, "rb") as handle:
                for chunk in iter(lambda: handle.read(BUFFER), b""):
                    writer.write(chunk)
        return writer.finish()
    except BaseException:
        writer.discard()
        raise


def remove_stored(folder, entry, keep=()):
    for name in stored_files(entry):
        if name not in keep:
            try:
                os.remove(os.path.join(folder, name))
            except FileNotFoundError:
                pass


def store_file(src, dest_folder, kind, plain_name=None, part_size=PART_SIZE, level=DEFAULT_LEVEL, compress=True,
               fat32_max=FAT32_MAX, min_compress=MIN_COMPRESS, stored_gz=None, update_descriptor=True):
    """Stores the plain file src in dest_folder as map.pmtiles / routing.tar.gz / places.sqlite.gz (+ parts), updates
    files.json (written last, atomically) and removes the previous stored files of that name. Returns the entry.
    stored_gz: an existing gzip stream of exactly this plain file (old add-on sidecar) to re-use instead of compressing.
    src may be the plain file inside dest_folder (convert); it is never deleted here."""
    chargers = kind == "chargers"
    if chargers:
        name = plain_name or os.path.basename(src)
    else:
        name = PLAIN_NAMES.get(kind)
        if name is None:
            raise LayoutError("unknown kind %r" % kind)
    _regular(src)
    os.makedirs(dest_folder, exist_ok=True)
    plain_size, plain_sha = _sha_and_size(src)
    if plain_size <= 0:
        raise LayoutError("%s is empty" % src)
    limit = MAX_CHARGER_BYTES if chargers else MAX_UNPACKED_BYTES
    if plain_size > limit:
        raise LayoutError("%s is %d bytes, more than %d allowed" % (src, plain_size, limit))
    storage = None
    encoding = "identity"
    if compress and kind in ("routing", "places") and plain_size >= min_compress:
        if stored_gz:
            storage = _write_stream_copy([stored_gz], dest_folder, name + ".gz", part_size, fat32_max)
            if storage["bytes"] > WORTH * plain_size:
                remove_stored(dest_folder, {"storage": {"parts": storage["parts"]}}, keep=(os.path.basename(stored_gz),))
                storage = None
        else:
            storage = _write_gzip(src, dest_folder, name + ".gz", part_size, fat32_max, level, plain_size, plain_sha)
        if storage is not None:
            encoding = "gzip"
    if storage is None:
        if os.path.abspath(src) == os.path.abspath(os.path.join(dest_folder, name)) and plain_size <= fat32_max:
            storage = {"bytes": plain_size, "sha256": plain_sha,
                       "parts": [{"file": name, "bytes": plain_size, "sha256": plain_sha}]}
        else:
            storage = _write_identity(src, dest_folder, name, part_size, fat32_max)
    entry = {"kind": kind, "bytes": plain_size, "sha256": plain_sha}
    entry["storage"] = {"encoding": encoding, "bytes": storage["bytes"], "sha256": storage["sha256"], "parts": storage["parts"]}
    entry = validate_entry(name, entry, chargers, fat32_max)
    if update_descriptor:
        entries, _problems = read_descriptor(dest_folder, chargers, fat32_max)
        old = entries.get(name)
        entries[name] = entry
        write_descriptor(dest_folder, entries)
        if old:
            remove_stored(dest_folder, old, keep=set(stored_files(entry)))
    return entry


def copy_stored(src_folder, name, entry, dest_folder, part_size=PART_SIZE, fat32_max=FAT32_MAX):
    """Copies one stored object byte for byte (a part bigger than fat32_max is re-cut). The stream and its sha256 stay
    the same. Returns the new entry (descriptor is NOT written)."""
    os.makedirs(dest_folder, exist_ok=True)
    storage = entry["storage"]
    paths = [os.path.join(src_folder, p["file"]) for p in storage["parts"]]
    for path in paths:
        _regular(path)
    stored = stored_name(name, storage["encoding"])
    if any(p["bytes"] > fat32_max for p in storage["parts"]):
        new = _write_stream_copy(paths, dest_folder, stored, part_size, fat32_max)
        if new["sha256"] != storage["sha256"] or new["bytes"] != storage["bytes"]:
            remove_stored(dest_folder, {"storage": new})
            raise LayoutError("%s changed while it was copied" % stored)
    else:
        parts = []
        for path, part in zip(paths, storage["parts"]):
            target = os.path.join(dest_folder, part["file"])
            tmp = os.path.join(dest_folder, ".store-%s.part" % uuid.uuid4().hex[:8])
            digest, total = hashlib.sha256(), 0
            try:
                with open(path, "rb") as reader, open(tmp, "xb") as writer:
                    for chunk in iter(lambda: reader.read(BUFFER), b""):
                        digest.update(chunk)
                        total += len(chunk)
                        writer.write(chunk)
                    writer.flush()
                    os.fsync(writer.fileno())
                if total != part["bytes"] or digest.hexdigest() != part["sha256"]:
                    raise LayoutError("%s does not match files.json (size or sha256)" % path)
                os.replace(tmp, target)
            finally:
                if os.path.exists(tmp):
                    os.remove(tmp)
            parts.append(dict(part))
        new = {"bytes": storage["bytes"], "sha256": storage["sha256"], "parts": parts}
    result = {"kind": entry["kind"], "bytes": entry["bytes"], "sha256": entry["sha256"],
              "storage": {"encoding": storage["encoding"], **new}}
    return validate_entry(name, result, entry["kind"] == "chargers", fat32_max)


# ------------------------------------------------------------------ verification

def verify_entry(folder, name, entry, fat32_max=FAT32_MAX):
    """Re-reads the stored parts (size + sha256 each), the whole stream, and for gzip the unpacked output (size capped at
    bytes + 1, sha256). Raises LayoutError with the reason; returns None when everything matches."""
    storage = entry["storage"]
    gz = storage["encoding"] == "gzip"
    whole, plain = hashlib.sha256(), hashlib.sha256()
    plain_total = 0
    dec = zlib.decompressobj(31) if gz else None
    limit = entry["bytes"]

    def take(data):
        nonlocal plain_total
        plain_total += len(data)
        if plain_total > limit:
            raise LayoutError("%s: unpacked data is bigger than the recorded %d bytes" % (name, limit))
        plain.update(data)

    for part in storage["parts"]:
        path = os.path.join(folder, part["file"])
        st = _regular(path)
        if st.st_size != part["bytes"]:
            raise LayoutError("%s: size is %d, files.json says %d" % (part["file"], st.st_size, part["bytes"]))
        digest = hashlib.sha256()
        with open(path, "rb") as handle:
            for chunk in iter(lambda: handle.read(BUFFER), b""):
                digest.update(chunk)
                whole.update(chunk)
                if gz:
                    buf = chunk
                    while True:
                        if dec.eof:
                            raise LayoutError("%s: data after the end of the gzip stream" % name)
                        try:
                            out = dec.decompress(buf, BUFFER)
                        except zlib.error as error:
                            raise LayoutError("%s: broken gzip data (%s)" % (name, error))
                        take(out)
                        if dec.unused_data:
                            raise LayoutError("%s: data after the end of the gzip stream" % name)
                        buf = dec.unconsumed_tail
                        if not buf and len(out) < BUFFER:
                            break
                else:
                    take(chunk)
        if digest.hexdigest() != part["sha256"]:
            raise LayoutError("%s: sha256 mismatch" % part["file"])
    if whole.hexdigest() != storage["sha256"]:
        raise LayoutError("%s: stored stream sha256 mismatch" % name)
    if gz and not dec.eof:
        raise LayoutError("%s: gzip stream is truncated" % name)
    if plain_total != entry["bytes"]:
        raise LayoutError("%s: unpacked size is %d, files.json says %d" % (name, plain_total, entry["bytes"]))
    if plain.hexdigest() != entry["sha256"]:
        raise LayoutError("%s: unpacked sha256 mismatch" % name)


def region_folders(root):
    """Sorted (id, path) of the region folders in root: names matching the id regex, real directories only."""
    found = []
    for name in sorted(os.listdir(root)):
        path = os.path.join(root, name)
        if REGION_ID_RE.match(name) and os.path.isdir(path) and not os.path.islink(path):
            found.append((name, path))
    return found


def verify_folder(folder, chargers=False, fat32_max=FAT32_MAX):
    """Problem texts of one folder (empty list = fine). A folder without any file entry is a problem."""
    try:
        entries, problems = read_descriptor(folder, chargers, fat32_max)
    except LayoutError as error:
        return [str(error)]
    result = list(problems.values())
    if not entries and not problems:
        result.append("%s: no files.json entries" % folder)
    for name in sorted(entries):
        try:
            verify_entry(folder, name, entries[name], fat32_max)
        except LayoutError as error:
            result.append(str(error))
    return result


def read_manifest(folder):
    path = os.path.join(folder, "manifest.json")
    if not os.path.isfile(path):
        return None
    try:
        with open(path, "r", encoding="utf-8-sig") as handle:
            data = json.load(handle)
    except (OSError, ValueError) as error:
        raise LayoutError("%s cannot be read: %s" % (path, error))
    if not isinstance(data, dict):
        raise LayoutError("%s is not a JSON object" % path)
    return data


def routing_providers(root, fat32_max=FAT32_MAX):
    """{group: [region ids with that routingGroup AND a routing entry]} (first id = the provider)."""
    result = {}
    for rid, path in region_folders(root):
        try:
            manifest = read_manifest(path) or {}
            entries, _ = read_descriptor(path, False, fat32_max)
        except LayoutError:
            continue
        group = manifest.get("routingGroup")
        if isinstance(group, str) and group and "routing.tar" in entries:
            result.setdefault(group, []).append(rid)
    return result


def verify_root(root, region=None, fat32_max=FAT32_MAX):
    """Problems of every region folder (and .resources/chargers) under root; also duplicate routing providers."""
    problems = []
    for rid, path in region_folders(root):
        if region and rid != region:
            continue
        problems.extend("%s: %s" % (rid, p) for p in verify_folder(path, False, fat32_max))
    chargers = os.path.join(root, CHARGERS_DIR)
    if not region and os.path.isdir(chargers):
        problems.extend("chargers: %s" % p for p in verify_folder(chargers, True, fat32_max))
    for group, ids in routing_providers(root, fat32_max).items():
        if len(ids) > 1:
            problems.append("routing group %s has several provider folders %s (only %s counts)" % (group, ids, ids[0]))
    return problems


def grouped_routing_name(group, sha, taken=()):
    """Installed file name of a shared routing file: <group>-<sha8>-tiles.tar (longer only on a clash)."""
    for length in range(8, 65):
        name = "%s-%s-tiles.tar" % (group, sha[:length])
        if name not in taken:
            return name
    raise LayoutError("no free name for the routing file of %s" % group)


# ------------------------------------------------------------------ converter

def _find_plain(folder, kind_name):
    path = os.path.join(folder, kind_name)
    return path if os.path.isfile(path) and not os.path.islink(path) else None


def convert_folder(folder, dry_run=False, keep_plain=False, part_size=PART_SIZE, level=DEFAULT_LEVEL,
                   fat32_max=FAT32_MAX, min_compress=MIN_COMPRESS, log=print):
    """Turns the plain files of one region folder into stored form. Returns the list of kinds converted."""
    entries, _ = read_descriptor(folder, False, fat32_max)
    done = []
    for kind, name in PLAIN_NAMES.items():
        plain = _find_plain(folder, name)
        if plain is None:
            continue
        entry = entries.get(name)
        if entry is not None and entry["storage"]["encoding"] == "identity" and stored_files(entry) == [name]:
            continue  # the plain file IS the stored object
        size, sha = _sha_and_size(plain)
        if entry is not None and entry["bytes"] == size and entry["sha256"] == sha:
            log("%s: %s is already stored, leftover plain file%s" % (folder, name, "" if keep_plain else " removed"))
            if not dry_run and not keep_plain:
                verify_entry(folder, name, entry, fat32_max)
                os.remove(plain)
            continue
        log("%s: %s %s" % (folder, name, "would be stored" if dry_run else "storing"))
        if dry_run:
            done.append(kind)
            continue
        sidecar = None
        gz_path = os.path.join(folder, name + ".gz")
        if os.path.isfile(gz_path) and os.path.getsize(gz_path) <= fat32_max and kind in ("routing", "places"):
            probe = {"kind": kind, "bytes": size, "sha256": sha, "storage": {
                "encoding": "gzip", "bytes": os.path.getsize(gz_path), "sha256": _sha_and_size(gz_path)[1],
                "parts": [{"file": name + ".gz", "bytes": os.path.getsize(gz_path), "sha256": _sha_and_size(gz_path)[1]}]}}
            try:
                verify_entry(folder, name, probe, fat32_max)
                sidecar = gz_path
                log("%s: re-using the existing %s.gz" % (folder, name))
            except LayoutError:
                sidecar = None
        new = store_file(plain, folder, kind, part_size=part_size, level=level, fat32_max=fat32_max,
                         min_compress=min_compress, stored_gz=sidecar)
        verify_entry(folder, name, new, fat32_max)
        if not keep_plain and stored_files(new) != [name]:
            os.remove(plain)
        entries[name] = new
        done.append(kind)
    if not dry_run and done:
        old = os.path.join(folder, "transfer.json")
        if os.path.isfile(old):
            os.remove(old)
        # sidecars that nobody describes (a not-worth gzip copy of a file now stored identity)
        entries, _ = read_descriptor(folder, False, fat32_max)
        for name in PLAIN_NAMES.values():
            stale = os.path.join(folder, name + ".gz")
            e = entries.get(name)
            if os.path.isfile(stale) and (e is None or e["storage"]["encoding"] != "gzip"):
                os.remove(stale)
    return done


def convert_root(root, region=None, **kw):
    count = 0
    for rid, path in region_folders(root):
        if region and rid != region:
            continue
        count += len(convert_folder(path, **kw))
    return count


def main(argv=None):
    p = argparse.ArgumentParser(description="Unified region layout: verify and convert a folder.")
    sub = p.add_subparsers(dest="cmd", required=True)
    v = sub.add_parser("verify", help="re-read every file and compare with files.json")
    v.add_argument("root")
    v.add_argument("--region")
    c = sub.add_parser("convert", help="turn plain files into stored form (for a folder no add-on is serving)")
    c.add_argument("root")
    c.add_argument("--region")
    c.add_argument("--dry-run", action="store_true")
    c.add_argument("--keep-plain", action="store_true")
    c.add_argument("--part-size", type=int, default=PART_SIZE // MIB, metavar="MIB")
    args = p.parse_args(argv)
    if not os.path.isdir(args.root):
        print("error: %s is not a folder" % args.root, file=sys.stderr)
        return 2
    try:
        if args.cmd == "verify":
            problems = verify_root(args.root, args.region)
            for line in problems:
                print("PROBLEM: " + line)
            print("OK" if not problems else "%d problem(s)" % len(problems))
            return 0 if not problems else 1
        if not MIN_PART_MIB <= args.part_size <= MAX_PART_MIB:
            p.error("--part-size must be %d to %d (MiB)" % (MIN_PART_MIB, MAX_PART_MIB))
        count = convert_root(args.root, args.region, dry_run=args.dry_run, keep_plain=args.keep_plain,
                             part_size=args.part_size * MIB)
        print("%d file(s) %s" % (count, "would be converted" if args.dry_run else "converted"))
        return 0
    except LayoutError as error:
        print("error: %s" % error, file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
