# -*- coding: utf-8 -*-
"""Tests for tools/make_usb_pack.py on tiny synthetic files (no network, nothing outside the pytest temp folder).

Run: python -m pytest tools/tests/test_make_usb_pack.py
"""
import gzip
import hashlib
import json
import os
import re
import sys

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..'))
import make_usb_pack as tool  # noqa: E402

SHA_RE = re.compile(r'^[0-9a-f]{64}$')


@pytest.fixture(autouse=True)
def _routing_check_stub(monkeypatch):
    """The routing files of these tests are not real tile extracts; tests/test_routing_check.py covers the check."""
    stub = {'path': 'x', 'bytes': 0, 'tiles': 0, 'levels': {}}
    monkeypatch.setattr(tool.routing_check, 'check', lambda path: dict(stub, path=path))


def write(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)
    return path


def sha(data):
    return hashlib.sha256(data).hexdigest()


def region_folder(tmp_path, name='oberpfalz', version='2026-11-19', manifest=True):
    folder = tmp_path / 'regions' / name
    write(folder / 'map.pmtiles', b'M' * 3000)
    write(folder / 'places.sqlite', b'P' * 2000)
    write(folder / 'routing.tar', b'R' * 4000)
    if manifest:
        (folder / 'manifest.json').write_text(json.dumps({'version': version}), encoding='utf-8')
    return folder


def run(tmp_path, *args):
    out = tmp_path / 'out'
    code = tool.main(['--out', str(out), '--package', 'com.example.app'] + [str(a) for a in args])
    return code, out


def test_refuses_without_an_output_folder(capsys):
    with pytest.raises(SystemExit) as stop:
        tool.main(['--map', 'x.pmtiles'])
    assert stop.value.code == 2
    assert '--out' in capsys.readouterr().err


def test_region_folder_gives_the_catalogue_names_hashes_and_version(tmp_path):
    folder = region_folder(tmp_path)
    code, out = run(tmp_path, '--region-dir', folder, '--no-compress')
    assert code == 0
    pack = out / 'carnav-update'
    manifest = json.loads((pack / 'MANIFEST.json').read_text(encoding='utf-8'))
    assert manifest['formatVersion'] == 1
    assert re.match(r'^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ$', manifest['created'])
    items = {i['kind']: i for i in manifest['items']}
    assert set(items) == {'map', 'places', 'routing'}
    assert items['map'] == {'kind': 'map', 'regionId': 'oberpfalz', 'version': '2026-11-19', 'file': 'oberpfalz.pmtiles',
                            'bytes': 3000, 'sha256': sha(b'M' * 3000)}
    assert items['places']['file'] == 'oberpfalz-places.sqlite'
    assert items['routing']['file'] == 'oberpfalz-tiles.tar'
    assert items['routing']['regionId'] == 'oberpfalz'
    for item in manifest['items']:
        assert SHA_RE.match(item['sha256'])
        data = (pack / item['file']).read_bytes()
        assert len(data) == item['bytes'] and sha(data) == item['sha256']


def test_readme_names_the_exact_folder_from_the_package(tmp_path):
    code, out = run(tmp_path, '--region-dir', region_folder(tmp_path))
    assert code == 0
    readme = (out / 'README.txt').read_text(encoding='utf-8')
    assert '<stick>\\Android\\data\\com.example.app\\files\\carnav-update\\' in readme
    assert 'oberpfalz.pmtiles' in readme


def test_application_id_is_read_from_the_real_gradle_file():
    assert tool.find_application_id() == 'com.smsoft.carnavigationhelper'


def test_version_argument_wins_and_is_required_without_a_manifest(tmp_path):
    folder = region_folder(tmp_path, manifest=False)
    code, _ = run(tmp_path, '--region-dir', folder)
    assert code == 2
    code, out = run(tmp_path, '--region-dir', folder, '--version', '7')
    assert code == 0
    manifest = json.loads((out / 'carnav-update' / 'MANIFEST.json').read_text(encoding='utf-8'))
    assert {i['version'] for i in manifest['items']} == {'7'}


def test_numeric_manifest_version_is_taken_as_text(tmp_path):
    folder = region_folder(tmp_path)
    (folder / 'manifest.json').write_text(json.dumps({'version': 12, 'id': 'oberpfalz'}), encoding='utf-8')
    code, out = run(tmp_path, '--region-dir', folder)
    assert code == 0
    manifest = json.loads((out / 'carnav-update' / 'MANIFEST.json').read_text(encoding='utf-8'))
    assert manifest['items'][0]['version'] == '12'


def test_explicit_files_with_a_shared_routing_group_and_chargers(tmp_path):
    routing = write(tmp_path / 'src' / 'germany-0123456789abcdef-tiles.tar', b'G' * 5000)
    chargers = write(tmp_path / 'src' / 'chargers-de.sqlite', b'C' * 1000)
    mp = write(tmp_path / 'src' / 'x.pmtiles', b'M' * 100)
    code, out = run(tmp_path, '--routing', routing, '--chargers', chargers, '--map', mp, '--region-id', 'bayern', '--version', '3')
    assert code == 0
    manifest = json.loads((out / 'carnav-update' / 'MANIFEST.json').read_text(encoding='utf-8'))
    items = {i['kind']: i for i in manifest['items']}
    assert items['routing']['file'] == 'germany-0123456789abcdef-tiles.tar'
    assert items['routing']['regionId'] == 'germany'
    assert items['chargers']['file'] == 'chargers-de.sqlite' and 'regionId' not in items['chargers']
    assert items['map']['file'] == 'bayern.pmtiles'


def test_chargers_alone_need_no_version(tmp_path):
    chargers = write(tmp_path / 'src' / 'chargers-de.sqlite', b'C' * 1000)
    code, out = run(tmp_path, '--chargers', chargers)
    assert code == 0
    item = json.loads((out / 'carnav-update' / 'MANIFEST.json').read_text(encoding='utf-8'))['items'][0]
    assert item['kind'] == 'chargers' and 'version' not in item


@pytest.mark.parametrize('region_id', ['Oberpfalz', 'a', '../x', 'ober pfalz', '-x'])
def test_bad_region_ids_are_refused(tmp_path, region_id):
    mp = write(tmp_path / 'x.pmtiles', b'M')
    code, _ = run(tmp_path, '--map', mp, '--region-id=' + region_id, '--version', '1')
    assert code == 2


def test_bad_charger_names_and_missing_files_are_refused(tmp_path):
    bad = write(tmp_path / 'src' / 'charg ers.sqlite', b'C')
    assert run(tmp_path, '--chargers', bad)[0] == 2
    assert run(tmp_path, '--map', tmp_path / 'nope.pmtiles', '--region-id', 'abc', '--version', '1')[0] == 2
    assert run(tmp_path)[0] == 2  # no sources


def test_routing_file_of_another_group_is_refused(tmp_path):
    routing = write(tmp_path / 'germany-0123456789abcdef-tiles.tar', b'G')
    code, _ = run(tmp_path, '--routing', routing, '--routing-group', 'austria', '--version', '1')
    assert code == 2


def test_an_existing_pack_is_not_overwritten_without_force(tmp_path):
    folder = region_folder(tmp_path)
    assert run(tmp_path, '--region-dir', folder)[0] == 0
    assert run(tmp_path, '--region-dir', folder)[0] == 2
    assert run(tmp_path, '--region-dir', folder, '--force')[0] == 0


def test_no_compress_refuses_a_file_of_4_gib_or_more(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(tool, 'FAT32_LIMIT', 2500)
    code, out = run(tmp_path, '--region-dir', region_folder(tmp_path), '--no-compress')
    assert code == 2
    err = capsys.readouterr().err
    assert 'FAT32' in err and '--no-compress' in err
    assert not (out / 'carnav-update' / 'MANIFEST.json').exists()


def test_the_same_file_twice_is_refused(tmp_path):
    folder = region_folder(tmp_path)
    assert run(tmp_path, '--region-dir', folder, '--region-dir', folder)[0] == 2


def test_not_enough_free_space_is_refused(tmp_path, monkeypatch):
    class Usage:
        free = 10
    monkeypatch.setattr(tool.shutil, 'disk_usage', lambda path: Usage)
    assert run(tmp_path, '--region-dir', region_folder(tmp_path))[0] == 2


# --- compressed transfer (formatVersion 2) ---------------------------------------------------------------------------

def manifest_of(out):
    return json.loads((out / 'carnav-update' / 'MANIFEST.json').read_text(encoding='utf-8'))


def joined_parts(pack, item):
    return b''.join((pack / p['file']).read_bytes() for p in item['transfer']['parts'])


def mixed_bytes(n, seed=1):
    """Text-like bytes that gzip shrinks but not to nothing (so a small part size gives several parts)."""
    words = [b'strasse', b'weg', b'platz', b'amberg', b'regensburg', b'tile', b'edge', b'node', b'1234', b'5678']
    out = bytearray()
    x = seed
    while len(out) < n:
        x = (x * 1103515245 + 12345) & 0x7fffffff
        out += words[x % len(words)] + bytes([32 + x % 90])
    return bytes(out[:n])


def check_parts(pack, item, part_size, plain):
    transfer = item['transfer']
    parts = transfer['parts']
    assert transfer['encoding'] == 'gzip'
    assert [p['file'] for p in parts] == ['%s.gz.%03d' % (item['file'], i + 1) for i in range(len(parts))]
    assert all(p['bytes'] == part_size for p in parts[:-1]) and 1 <= parts[-1]['bytes'] <= part_size
    assert transfer['bytes'] == sum(p['bytes'] for p in parts)
    for p in parts:
        data = (pack / p['file']).read_bytes()
        assert len(data) == p['bytes'] and sha(data) == p['sha256']
    assert gzip.decompress(joined_parts(pack, item)) == plain
    assert item['bytes'] == len(plain) and item['sha256'] == sha(plain)
    assert not (pack / item['file']).exists()  # only the parts are on the stick


def test_routing_places_and_chargers_are_compressed_and_split(tmp_path):
    routing, places, chargers = mixed_bytes(40000, 1), mixed_bytes(30000, 2), mixed_bytes(20000, 3)
    folder = tmp_path / 'regions' / 'oberpfalz'
    write(folder / 'map.pmtiles', b'M' * 3000)
    write(folder / 'places.sqlite', places)
    write(folder / 'routing.tar', routing)
    (folder / 'manifest.json').write_text(json.dumps({'version': '1'}), encoding='utf-8')
    ch = write(tmp_path / 'src' / 'chargers-de.sqlite', chargers)
    out = tmp_path / 'out'
    args = tool.make_parser().parse_args(['--out', str(out), '--region-dir', str(folder), '--chargers', str(ch)])
    manifest, warnings = tool.build_pack(tool.collect_sources(args), str(out), 'com.example.app', part_size=700)
    assert warnings == []
    assert manifest['formatVersion'] == 2 == manifest_of(out)['formatVersion']
    pack = out / 'carnav-update'
    items = {i['kind']: i for i in manifest['items']}
    assert len(items['routing']['transfer']['parts']) > 1
    check_parts(pack, items['routing'], 700, routing)
    check_parts(pack, items['places'], 700, places)
    check_parts(pack, items['chargers'], 700, chargers)
    # a map below 4 GiB stays plain
    assert 'transfer' not in items['map']
    assert (pack / 'oberpfalz.pmtiles').read_bytes() == b'M' * 3000
    readme = (out / 'README.txt').read_text(encoding='utf-8')
    assert 'compressed, %d parts' % len(items['routing']['transfer']['parts']) in readme
    assert 'format this app does' in readme and 'FAT32' in readme


def test_compressed_output_is_deterministic(tmp_path):
    folder = region_folder(tmp_path)
    a = tool.build_pack(tool.region_dir_sources(str(folder), None), str(tmp_path / 'a'), 'p', part_size=50)[0]
    b = tool.build_pack(tool.region_dir_sources(str(folder), None), str(tmp_path / 'b'), 'p', part_size=50)[0]
    assert [i.get('transfer') for i in a['items']] == [i.get('transfer') for i in b['items']]


def test_cli_part_size_and_level(tmp_path):
    folder = region_folder(tmp_path)
    code, out = run(tmp_path, '--region-dir', folder, '--part-size', '1', '--gzip-level', '9')
    assert code == 0
    items = {i['kind']: i for i in manifest_of(out)['items']}
    assert len(items['routing']['transfer']['parts']) == 1  # tiny data, one part of up to 1 MiB
    assert items['routing']['transfer']['parts'][0]['file'] == 'oberpfalz-tiles.tar.gz.001'
    for bad in (['--part-size', '4096'], ['--part-size', '0'], ['--gzip-level', '10'], ['--gzip-level', '0']):
        with pytest.raises(SystemExit):
            tool.main(['--out', str(tmp_path / 'x'), '--region-dir', str(folder)] + bad)


def test_no_compress_writes_format_1_plain_copies(tmp_path):
    code, out = run(tmp_path, '--region-dir', region_folder(tmp_path), '--no-compress')
    assert code == 0
    manifest = manifest_of(out)
    assert manifest['formatVersion'] == 1
    assert all('transfer' not in i for i in manifest['items'])
    assert not list((out / 'carnav-update').glob('*.gz.*'))
    assert 'format this app does' not in (out / 'README.txt').read_text(encoding='utf-8')


def test_a_map_of_4_gib_or_more_is_compressed_and_split(tmp_path, monkeypatch):
    monkeypatch.setattr(tool, 'FAT32_LIMIT', 2500)
    folder = region_folder(tmp_path)
    manifest, _ = tool.build_pack(tool.region_dir_sources(str(folder), None), str(tmp_path / 'out'), 'p', part_size=10)
    items = {i['kind']: i for i in manifest['items']}
    assert manifest['formatVersion'] == 2
    check_parts(tmp_path / 'out' / 'carnav-update', items['map'], 10, b'M' * 3000)


def test_a_big_file_that_does_not_shrink_stays_compressed_and_split(tmp_path, monkeypatch):
    monkeypatch.setattr(tool, 'FAT32_LIMIT', 2500)
    data = os.urandom(3000)
    mp = write(tmp_path / 'src' / 'x.pmtiles', data)
    manifest, _ = tool.build_pack([tool.Source('map', 'abc', '1', str(mp), 'abc.pmtiles')], str(tmp_path / 'out'), 'p',
                                  part_size=1000)
    item = manifest['items'][0]
    assert item['transfer']['bytes'] >= 3000  # random data: gzip is bigger, but the parts are needed for FAT32
    check_parts(tmp_path / 'out' / 'carnav-update', item, 1000, data)


def test_a_result_that_is_not_smaller_falls_back_to_plain(tmp_path):
    data = os.urandom(3000)
    routing = write(tmp_path / 'src' / 'abc-tiles.tar', data)
    manifest, _ = tool.build_pack([tool.Source('routing', 'abc', '1', str(routing), 'abc-tiles.tar')],
                                  str(tmp_path / 'out'), 'p', part_size=1000)
    item = manifest['items'][0]
    assert 'transfer' not in item and manifest['formatVersion'] == 1
    pack = tmp_path / 'out' / 'carnav-update'
    assert (pack / 'abc-tiles.tar').read_bytes() == data
    assert not list(pack.glob('*.gz.*'))


def test_force_removes_stale_parts_of_an_earlier_build(tmp_path):
    folder = region_folder(tmp_path)
    write(folder / 'routing.tar', mixed_bytes(40000))
    assert run(tmp_path, '--region-dir', folder, '--part-size', '1')[0] == 0
    pack = tmp_path / 'out' / 'carnav-update'
    write(pack / 'oberpfalz-tiles.tar.gz.007', b'stale')
    write(pack / 'old-places.sqlite', b'stale')
    write(pack / 'notes.txt', b'keep me')
    assert run(tmp_path, '--region-dir', folder, '--force')[0] == 0
    assert not (pack / 'oberpfalz-tiles.tar.gz.007').exists()
    assert not (pack / 'old-places.sqlite').exists()
    assert (pack / 'notes.txt').read_bytes() == b'keep me'
    names = {p['file'] for i in manifest_of(tmp_path / 'out')['items'] for p in i.get('transfer', {}).get('parts', [])}
    assert {p.name for p in pack.glob('*.gz.*')} == names


def test_too_many_parts_are_refused_and_cleaned(tmp_path, monkeypatch):
    monkeypatch.setattr(tool, 'MAX_PARTS', 3)
    routing = write(tmp_path / 'src' / 'abc-tiles.tar', mixed_bytes(40000))
    with pytest.raises(tool.PackError):
        tool.build_pack([tool.Source('routing', 'abc', '1', str(routing), 'abc-tiles.tar')], str(tmp_path / 'out'), 'p',
                        part_size=100)
    assert not list((tmp_path / 'out' / 'carnav-update').glob('*.gz.*'))


def test_bad_part_size_and_level_are_refused():
    with pytest.raises(tool.PackError):
        tool.build_pack([], 'x', 'p', part_size=0)
    with pytest.raises(tool.PackError):
        tool.build_pack([], 'x', 'p', part_size=tool.FAT32_LIMIT)
    with pytest.raises(tool.PackError):
        tool.build_pack([], 'x', 'p', level=0)


def test_free_space_counts_only_plain_files_and_one_part_of_compressed_ones(tmp_path, monkeypatch):
    folder = region_folder(tmp_path)  # 3000 + 2000 + 4000 bytes; places and routing are compressed, the map is plain

    class Usage:
        free = 3000 + tool.MARGIN + 4000 - 1  # the map (plain) + the margin + the largest compressed file, 1 byte short
    monkeypatch.setattr(tool.shutil, 'disk_usage', lambda path: Usage)
    with pytest.raises(tool.PackError):
        tool.build_pack(tool.region_dir_sources(str(folder), None), str(tmp_path / 'out'), 'p')
    Usage.free += 1
    tool.build_pack(tool.region_dir_sources(str(folder), None), str(tmp_path / 'out2'), 'p')


def test_manifest_too_big_for_the_app_is_refused(tmp_path):
    folder = region_folder(tmp_path)
    with pytest.raises(tool.PackError):
        tool.build_pack(tool.region_dir_sources(str(folder), None), str(tmp_path / 'out'), 'p', part_size=1)
