# -*- coding: utf-8 -*-
"""Tests for tools/region_layout.py (descriptor, parts, verify, converter) on tiny files with a tiny FAT32_MAX.

Run: python -m pytest tools/tests/test_region_layout.py
"""
import copy
import gzip
import hashlib
import json
import os
import sys

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..'))
import region_layout as rl  # noqa: E402

FIXTURE = os.path.join(os.path.dirname(__file__), 'fixtures', 'unified')
SMALL = dict(fat32_max=250, part_size=100, min_compress=0)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def mixed(size):
    import random
    return random.Random(size).randbytes(size // 2) + b'\0' * (size - size // 2)


def put(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data.encode() if isinstance(data, str) else data)
    return str(path)


def test_golden_fixture_verifies_and_has_the_documented_shape():
    assert rl.verify_root(FIXTURE, fat32_max=250) == []
    entries, problems = rl.read_descriptor(os.path.join(FIXTURE, 'demo-bw'), fat32_max=250)
    assert not problems
    routing = entries['routing.tar']
    assert routing['storage']['encoding'] == 'gzip'
    assert [p['file'] for p in routing['storage']['parts']] == ['routing.tar.gz.001', 'routing.tar.gz.002', 'routing.tar.gz.003']
    assert entries['map.pmtiles']['storage']['encoding'] == 'identity'
    assert rl.routing_providers(FIXTURE, 250) == {'germany': ['demo-bw']}
    # manual recovery: cat parts | gunzip gives the plain file
    stream = b''.join(open(os.path.join(FIXTURE, 'demo-bw', p['file']), 'rb').read() for p in routing['storage']['parts'])
    assert sha(gzip.decompress(stream)) == routing['sha256']


def test_small_stream_is_one_file_and_big_stream_is_numbered_parts(tmp_path):
    src = put(tmp_path / 'in' / 'p.sqlite', mixed(400))
    dest = tmp_path / 'r'
    one = rl.store_file(src, str(dest), 'places', part_size=100, min_compress=0)  # real FAT32_MAX: ONE file
    assert [p['file'] for p in one['storage']['parts']] == ['places.sqlite.gz']
    dest = tmp_path / 'r2'
    many = rl.store_file(src, str(dest), 'places', part_size=100, fat32_max=150, min_compress=0)
    assert len(many['storage']['parts']) >= 2
    assert all(p['file'].startswith('places.sqlite.gz.') for p in many['storage']['parts'])
    names = sorted(os.listdir(dest))
    assert 'places.sqlite.gz' not in names  # a split object never also exists unnumbered
    assert rl.verify_folder(str(dest), fat32_max=150) == []


def test_part_cut_that_fits_one_file_is_merged(tmp_path):
    src = put(tmp_path / 'p.sqlite', mixed(400))
    entry = rl.store_file(src, str(tmp_path / 'r'), 'places', part_size=50, min_compress=0)
    assert len(entry['storage']['parts']) == 1 and entry['storage']['parts'][0]['file'] == 'places.sqlite.gz'
    assert rl.verify_folder(str(tmp_path / 'r')) == []


def test_map_is_identity_and_split_when_bigger_than_fat32(tmp_path):
    src = put(tmp_path / 'm.pmtiles', b'M' * 600)
    entry = rl.store_file(src, str(tmp_path / 'r'), 'map', part_size=200, fat32_max=250)
    assert entry['storage']['encoding'] == 'identity'
    assert [p['file'] for p in entry['storage']['parts']] == ['map.pmtiles.001', 'map.pmtiles.002', 'map.pmtiles.003']
    assert entry['storage']['sha256'] == entry['sha256']
    assert rl.verify_folder(str(tmp_path / 'r'), fat32_max=250) == []


def test_gzip_is_dropped_when_it_saves_less_than_five_percent(tmp_path):
    import random
    src = put(tmp_path / 'r.tar', random.Random(1).randbytes(2000))
    entry = rl.store_file(src, str(tmp_path / 'r'), 'routing', min_compress=0)
    assert entry['storage']['encoding'] == 'identity'
    assert sorted(os.listdir(tmp_path / 'r')) == ['files.json', 'routing.tar']


def test_small_files_stay_identity_by_default(tmp_path):
    src = put(tmp_path / 'p.sqlite', b'P' * 5000)
    assert rl.store_file(src, str(tmp_path / 'r'), 'places')['storage']['encoding'] == 'identity'


def test_replacing_a_file_removes_stale_parts(tmp_path):
    dest = str(tmp_path / 'r')
    rl.store_file(put(tmp_path / 'a.tar', mixed(900)), dest, 'routing', **SMALL)
    big = os.listdir(dest)
    assert any(n.endswith('.003') for n in big)
    rl.store_file(put(tmp_path / 'b.tar', b'x' * 5000), dest, 'routing', part_size=100, min_compress=0)
    assert sorted(os.listdir(dest)) == ['files.json', 'routing.tar.gz']


def good_entry():
    return copy.deepcopy(rl.read_descriptor(os.path.join(FIXTURE, 'demo-bw'), fat32_max=250)[0]['routing.tar'])


@pytest.mark.parametrize('mutate, text', [
    (lambda e: e.update(kind='map'), 'kind'),
    (lambda e: e.update(bytes=0), 'bytes'),
    (lambda e: e.update(sha256='XYZ'), 'sha256'),
    (lambda e: e['storage'].update(encoding='zstd'), 'unknown encoding'),
    (lambda e: e['storage']['parts'][1].update(file='routing.tar.gz.003'), 'part file name'),
    (lambda e: e['storage']['parts'][0].update(bytes=99), 'sum'),
    (lambda e: e['storage'].update(parts=[]), 'parts'),
    (lambda e: e['storage'].update(bytes=1), 'sum'),
    (lambda e: e.pop('storage'), 'storage'),
])
def test_validate_entry_rejects(mutate, text):
    entry = good_entry()
    mutate(entry)
    with pytest.raises(rl.LayoutError) as error:
        rl.validate_entry('routing.tar', entry, fat32_max=250)
    assert text in str(error.value)


def test_validate_entry_identity_must_equal_plain():
    entry = {'kind': 'map', 'bytes': 10, 'sha256': sha(b'a'),
             'storage': {'encoding': 'identity', 'bytes': 10, 'sha256': sha(b'b'),
                         'parts': [{'file': 'map.pmtiles', 'bytes': 10, 'sha256': sha(b'b')}]}}
    with pytest.raises(rl.LayoutError):
        rl.validate_entry('map.pmtiles', entry)


def test_descriptor_layout_rules():
    assert rl.parse_descriptor({'version': 1, 'files': {}}) == ({}, {})  # old HA hash cache = no descriptor
    with pytest.raises(rl.LayoutError):
        rl.parse_descriptor({'layout': 2, 'files': {}})
    entries, problems = rl.parse_descriptor({'layout': 1, 'files': {'routing.tar': {}, 'other.bin': {}}, 'future': 1})
    assert entries == {} and set(problems) == {'routing.tar', 'other.bin'}


def test_verify_detects_flipped_byte_wrong_size_and_missing_part(tmp_path):
    shutil_copy(FIXTURE, tmp_path / 'u')
    root = str(tmp_path / 'u')
    part = os.path.join(root, 'demo-bw', 'routing.tar.gz.002')
    data = bytearray(open(part, 'rb').read())
    data[5] ^= 1
    with open(part, 'wb') as handle:
        handle.write(bytes(data))
    assert any('sha256 mismatch' in p for p in rl.verify_root(root, fat32_max=250))
    with open(part, 'wb') as handle:
        handle.write(bytes(data[:-1]))
    assert any('size is' in p for p in rl.verify_root(root, fat32_max=250))
    os.remove(part)
    assert any('does not exist' in p for p in rl.verify_root(root, fat32_max=250))


def shutil_copy(src, dst):
    import shutil
    shutil.copytree(str(src), str(dst))


def test_verify_checks_the_unpacked_sha_and_caps_a_gzip_bomb(tmp_path):
    folder = tmp_path / 'r'
    folder.mkdir()
    plain = b'A' * 3000
    stream = gzip.compress(plain, mtime=0)
    (folder / 'places.sqlite.gz').write_bytes(stream)

    def entry(bytes_, sha_):
        return {'kind': 'places', 'bytes': bytes_, 'sha256': sha_, 'storage': {
            'encoding': 'gzip', 'bytes': len(stream), 'sha256': sha(stream),
            'parts': [{'file': 'places.sqlite.gz', 'bytes': len(stream), 'sha256': sha(stream)}]}}
    rl.verify_entry(str(folder), 'places.sqlite', entry(3000, sha(plain)))
    with pytest.raises(rl.LayoutError, match='bigger than'):
        rl.verify_entry(str(folder), 'places.sqlite', entry(100, sha(plain)))
    with pytest.raises(rl.LayoutError, match='unpacked size'):
        rl.verify_entry(str(folder), 'places.sqlite', entry(4000, sha(plain)))
    with pytest.raises(rl.LayoutError, match='unpacked sha256'):
        rl.verify_entry(str(folder), 'places.sqlite', entry(3000, sha(b'other')))


def test_duplicate_routing_provider_is_a_problem(tmp_path):
    shutil_copy(FIXTURE, tmp_path / 'u')
    root = tmp_path / 'u'
    shutil_copy(root / 'demo-bw', root / 'aaa-copy')
    problems = rl.verify_root(str(root), fat32_max=250)
    assert any('several provider folders' in p for p in problems)


def test_grouped_routing_name_grows_on_clash():
    sha64 = 'ab' * 32
    assert rl.grouped_routing_name('germany', sha64) == 'germany-abababab-tiles.tar'
    assert rl.grouped_routing_name('germany', sha64, {'germany-abababab-tiles.tar'}) == 'germany-ababababa-tiles.tar'


def test_convert_plain_folder_deletes_plain_only_after_verify(tmp_path):
    folder = tmp_path / 'root' / 'oberpfalz'
    plain = mixed(2000)
    put(folder / 'routing.tar', plain)
    put(folder / 'places.sqlite', b'P' * 4000)
    put(folder / 'map.pmtiles', b'M' * 3000)
    put(folder / 'files.json', json.dumps({'version': 1, 'files': {'routing.tar': {'size': 1}}}))  # old cache
    put(folder / 'transfer.json', '{}')
    root = str(tmp_path / 'root')
    assert rl.convert_root(root, dry_run=True, min_compress=0, log=lambda *a: None) == 3
    assert (folder / 'routing.tar').exists() and (folder / 'transfer.json').exists()
    assert rl.convert_root(root, min_compress=0, log=lambda *a: None) == 3
    assert sorted(os.listdir(folder)) == ['files.json', 'map.pmtiles', 'places.sqlite.gz', 'routing.tar.gz']
    assert rl.verify_root(root) == []
    entries, _ = rl.read_descriptor(str(folder))
    assert entries['routing.tar']['sha256'] == sha(plain)
    assert rl.convert_root(root, min_compress=0, log=lambda *a: None) == 0  # idempotent


def test_convert_reuses_a_valid_old_sidecar_and_ignores_a_bad_one(tmp_path):
    folder = tmp_path / 'root' / 'oberpfalz'
    plain = mixed(2000)
    old = gzip.compress(plain, 1, mtime=0)
    put(folder / 'routing.tar', plain)
    put(folder / 'routing.tar.gz', old)
    put(folder / 'places.sqlite', b'P' * 4000)
    put(folder / 'places.sqlite.gz', gzip.compress(b'something else', mtime=0))
    rl.convert_root(str(tmp_path / 'root'), min_compress=0, log=lambda *a: None)
    entries, _ = rl.read_descriptor(str(folder))
    assert (folder / 'routing.tar.gz').read_bytes() == old  # re-used byte for byte
    assert entries['routing.tar']['storage']['sha256'] == sha(old)
    assert rl.verify_folder(str(folder)) == []
    assert gzip.decompress((folder / 'places.sqlite.gz').read_bytes()) == b'P' * 4000  # bad sidecar replaced


def test_convert_resplits_a_big_map_and_keep_plain(tmp_path):
    folder = tmp_path / 'root' / 'bavaria'
    put(folder / 'map.pmtiles', b'M' * 600)
    rl.convert_root(str(tmp_path / 'root'), part_size=200, fat32_max=250, log=lambda *a: None)
    assert sorted(os.listdir(folder)) == ['files.json', 'map.pmtiles.001', 'map.pmtiles.002', 'map.pmtiles.003']
    put(folder / 'places.sqlite', b'P' * 4000)
    rl.convert_root(str(tmp_path / 'root'), keep_plain=True, min_compress=0, part_size=200, fat32_max=250,
                    log=lambda *a: None)
    assert (folder / 'places.sqlite').exists() and (folder / 'places.sqlite.gz').exists()


def test_convert_removes_a_leftover_plain_equal_to_the_descriptor(tmp_path):
    folder = tmp_path / 'root' / 'bavaria'
    plain = b'P' * 4000
    put(folder / 'places.sqlite', plain)
    rl.convert_root(str(tmp_path / 'root'), min_compress=0, log=lambda *a: None)
    put(folder / 'places.sqlite', plain)
    rl.convert_root(str(tmp_path / 'root'), min_compress=0, log=lambda *a: None)
    assert not (folder / 'places.sqlite').exists()


def test_cli_verify_and_convert(tmp_path, capsys):
    shutil_copy(FIXTURE, tmp_path / 'u')
    assert rl.main(['verify', str(tmp_path / 'u')]) == 0  # real FAT32_MAX: tiny parts are fine
    assert 'OK' in capsys.readouterr().out
    put(tmp_path / 'c' / 'abc' / 'places.sqlite', b'P' * 4000)
    assert rl.main(['convert', str(tmp_path / 'c'), '--dry-run']) == 0
    assert (tmp_path / 'c' / 'abc' / 'places.sqlite').exists()
    assert rl.main(['convert', str(tmp_path / 'c')]) == 0
    assert rl.main(['verify', str(tmp_path / 'c')]) == 0
    assert rl.main(['verify', str(tmp_path / 'missing')]) == 2


def test_verify_rejects_data_after_the_gzip_stream_even_in_the_same_chunk(tmp_path):
    raw = mixed(3000)
    for extra in (b'XYZ', gzip.compress(b'')):
        data = gzip.compress(raw, 6, mtime=0) + extra
        (tmp_path / 'routing.tar.gz').write_bytes(data)
        entry = rl.validate_entry('routing.tar', {
            'kind': 'routing', 'bytes': len(raw), 'sha256': sha(raw),
            'storage': {'encoding': 'gzip', 'bytes': len(data), 'sha256': sha(data),
                        'parts': [{'file': 'routing.tar.gz', 'bytes': len(data), 'sha256': sha(data)}]}})
        with pytest.raises(rl.LayoutError):
            rl.verify_entry(str(tmp_path), 'routing.tar', entry)
