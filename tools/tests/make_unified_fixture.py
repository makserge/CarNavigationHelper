# -*- coding: utf-8 -*-
"""Writes the tiny golden folder tests/fixtures/unified (layout 1): run  python tools/tests/make_unified_fixture.py
Contents: demo-bw (provider of routing group germany: map identity, routing gzip in 3 parts of 100 bytes, places gzip),
demo-by (grouped member: map + places), .resources/chargers. Data is deterministic pseudo random, so the gzip stays large."""
import hashlib
import json
import os
import random
import shutil
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, '..'))
import region_layout as layout  # noqa: E402

DEST = os.path.join(HERE, 'fixtures', 'unified')
CREATED = '2026-11-25T10:00:00Z'


def blob(seed, size):
    return random.Random(seed).randbytes(size)


def manifest(rid, group=None):
    data = {'id': rid, 'name': {'de': rid, 'en': rid}, 'bounds': [8.9, 47.5, 13.9, 50.6], 'version': '2026-11-25',
            'source': 'fixture', 'license': 'ODbL', 'created': CREATED}
    if group:
        data['routingGroup'] = group
    return data


def build(dest=DEST):
    if os.path.isdir(dest):
        shutil.rmtree(dest)
    tmp = dest + '.src'
    os.makedirs(tmp)
    for name, data in (('map.pmtiles', blob(1, 220)), ('routing.tar', blob(2, 260) + b'\0' * 200), ('places.sqlite', b'P' * 4000),
                       ('map2.pmtiles', blob(3, 200)), ('places2.sqlite', b'Q' * 3000), ('chargers-de.sqlite', blob(4, 150))):
        with open(os.path.join(tmp, name), 'wb') as handle:
            handle.write(data)
    plan = {'demo-bw': ('germany', {'map': 'map.pmtiles', 'routing': 'routing.tar', 'places': 'places.sqlite'}),
            'demo-by': ('germany', {'map': 'map2.pmtiles', 'places': 'places2.sqlite'})}
    for rid, (group, files) in plan.items():
        folder = os.path.join(dest, rid)
        os.makedirs(folder)
        with open(os.path.join(folder, 'manifest.json'), 'w', encoding='utf-8', newline='\n') as handle:
            handle.write(json.dumps(manifest(rid, group), indent=2) + '\n')
        entries = {}
        for kind, src in files.items():
            entries[layout.PLAIN_NAMES[kind]] = layout.store_file(os.path.join(tmp, src), folder, kind, part_size=100,
                                                                  fat32_max=250, min_compress=0, update_descriptor=False)
        layout.write_descriptor(folder, entries, CREATED, 'fixture')
    cdir = os.path.join(dest, layout.CHARGERS_DIR)
    os.makedirs(cdir)
    entry = layout.store_file(os.path.join(tmp, 'chargers-de.sqlite'), cdir, 'chargers', update_descriptor=False)
    layout.write_descriptor(cdir, {'chargers-de.sqlite': entry}, CREATED, 'fixture')
    shutil.rmtree(tmp)


if __name__ == '__main__':
    build()
    print('written', DEST)
