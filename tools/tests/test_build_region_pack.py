# -*- coding: utf-8 -*-
"""Tests for tools/build_region_pack.py: gzip transfer files and the "transfer" block of the catalogue entry.

Run: python -m pytest tools/tests/test_build_region_pack.py
"""
import gzip
import hashlib
import json
import os
import sys

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..'))
import build_region_pack as tool  # noqa: E402
import pytest  # noqa: E402


@pytest.fixture(autouse=True)
def _routing_check_stub(monkeypatch):
    """The routing files of these tests are not real tile extracts; tests/test_routing_check.py covers the check."""
    monkeypatch.setattr(tool.routing_check, 'check', lambda path: {'path': path, 'bytes': 0, 'tiles': 0, 'levels': {}})


def write(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)
    return str(path)


def sha(data):
    return hashlib.sha256(data).hexdigest()


ROUTING = b'valhalla tile 0123 ' * 800
PLACES = b'Amberg Regensburg Hauptstrasse ' * 500
MAP = b'M' * 4000


def sources(tmp_path):
    return {
        'map': write(tmp_path / 'src' / 'm.pmtiles', MAP),
        'routing': write(tmp_path / 'src' / 't.tar', ROUTING),
        'places': write(tmp_path / 'src' / 'p.sqlite', PLACES),
    }


def test_routing_and_places_get_gz_and_transfer_map_does_not(tmp_path):
    out = tmp_path / 'out'
    entry = tool.build_pack('demo', 'Demo', sources(tmp_path), str(out))
    files = {f['kind']: f for f in entry['files']}
    assert 'transfer' not in files['map']
    assert not (out / 'demo.pmtiles.gz').exists()
    for kind, name, plain in (('routing', 'demo-tiles.tar', ROUTING), ('places', 'demo-places.sqlite', PLACES)):
        f = files[kind]
        # the plain description is unchanged: old apps download and install exactly this
        assert (f['name'], f['url'], f['bytes'], f['sha256']) == (name, name, len(plain), sha(plain))
        assert (out / name).read_bytes() == plain
        gz = (out / (name + '.gz')).read_bytes()
        assert f['transfer'] == {'encoding': 'gzip', 'url': name + '.gz', 'bytes': len(gz), 'sha256': sha(gz)}
        assert len(gz) < len(plain)
        assert gzip.decompress(gz) == plain
        assert gz[4:8] == b'\0\0\0\0' and gz[3] & 0x08 == 0  # mtime 0, no file name in the header
    assert not list(out.glob('*.tmp'))


def test_output_is_deterministic(tmp_path):
    src = sources(tmp_path)
    a = tool.build_pack('demo', 'Demo', src, str(tmp_path / 'a'))
    b = tool.build_pack('demo', 'Demo', src, str(tmp_path / 'b'))
    assert a == b
    assert (tmp_path / 'a' / 'demo-tiles.tar.gz').read_bytes() == (tmp_path / 'b' / 'demo-tiles.tar.gz').read_bytes()


def test_gzip_level_changes_nothing_but_the_gz(tmp_path):
    src = sources(tmp_path)
    fast = tool.build_pack('demo', 'Demo', src, str(tmp_path / 'a'), level=1)
    best = tool.build_pack('demo', 'Demo', src, str(tmp_path / 'b'), level=9)
    for f1, f9 in zip(fast['files'], best['files']):
        assert (f1['bytes'], f1['sha256']) == (f9['bytes'], f9['sha256'])
    assert gzip.decompress((tmp_path / 'b' / 'demo-tiles.tar.gz').read_bytes()) == ROUTING


def test_no_compress_writes_no_gz_and_removes_a_stale_one(tmp_path):
    out = tmp_path / 'out'
    tool.build_pack('demo', 'Demo', sources(tmp_path), str(out))
    assert (out / 'demo-tiles.tar.gz').exists()
    entry = tool.build_pack('demo', 'Demo', sources(tmp_path), str(out), compress=False)
    assert all('transfer' not in f for f in entry['files'])
    assert not list(out.glob('*.gz'))
    assert tool.main(['--id', 'demo', '--name', 'Demo', '--out', str(tmp_path / 'cli'), '--no-compress',
                      '--routing', sources(tmp_path)['routing']]) == 0
    assert not list((tmp_path / 'cli').glob('*.gz'))


def test_data_that_does_not_shrink_stays_plain(tmp_path):
    out = tmp_path / 'out'
    data = os.urandom(3000)
    entry = tool.build_pack('demo', 'Demo', {'places': write(tmp_path / 'r.bin', data)}, str(out))
    assert 'transfer' not in entry['files'][0]
    assert not (out / 'demo-places.sqlite.gz').exists()
    assert (out / 'demo-places.sqlite').read_bytes() == data


def test_merge_keeps_transfer_of_new_and_other_entries(tmp_path):
    cat = tmp_path / 'regions.json'
    other = {'id': 'zzz', 'name': 'Other', 'files': [
        {'kind': 'routing', 'name': 'zzz-tiles.tar', 'url': 'zzz-tiles.tar', 'bytes': 10, 'sha256': 'a' * 64,
         'transfer': {'encoding': 'gzip', 'url': 'zzz-tiles.tar.gz', 'bytes': 5, 'sha256': 'b' * 64}}]}
    cat.write_text(json.dumps({'version': 2, 'regions': [other]}), encoding='utf-8')
    entry = tool.build_pack('demo', 'Demo', sources(tmp_path), str(tmp_path / 'out'))
    result = tool.merge_catalogue(str(cat), entry)
    assert [r['id'] for r in result['regions']] == ['demo', 'zzz']
    assert result['regions'][1] == other
    assert result['regions'][0]['files'][1]['transfer']['url'] == 'demo-tiles.tar.gz'
    assert json.loads(cat.read_text(encoding='utf-8')) == result


def test_cli_prints_the_entry_with_transfer(tmp_path, capsys):
    src = sources(tmp_path)
    assert tool.main(['--id', 'demo', '--name', 'Demo', '--out', str(tmp_path / 'out'), '--routing', src['routing'],
                      '--gzip-level', '9']) == 0
    entry = json.loads(capsys.readouterr().out)
    assert entry['files'][0]['transfer']['encoding'] == 'gzip'


def test_selftest_still_passes():
    assert tool.main(['--selftest']) == 0
