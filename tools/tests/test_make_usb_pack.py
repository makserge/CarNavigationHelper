# -*- coding: utf-8 -*-
"""Tests for tools/make_usb_pack.py (unified region layout) on tiny synthetic files; nothing outside the pytest temp folder.

Run: python -m pytest tools/tests/test_make_usb_pack.py
"""
import gzip
import hashlib
import json
import os
import random
import shutil
import sys

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..'))
import make_usb_pack as tool  # noqa: E402
import region_layout as rl  # noqa: E402

FIXTURE = os.path.join(os.path.dirname(__file__), 'fixtures', 'unified')


@pytest.fixture(autouse=True)
def _routing_check_stub(monkeypatch):
    """The routing files of these tests are not real tile extracts; tests/test_routing_check.py covers the check."""
    stub = {'path': 'x', 'bytes': 0, 'tiles': 0, 'levels': {}}
    monkeypatch.setattr(tool.routing_check, 'check', lambda path: dict(stub, path=path))
    monkeypatch.setattr(tool.layout, 'MIN_COMPRESS', 0)  # tiny test files should still be gzip candidates


def write(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data.encode() if isinstance(data, str) else data)
    return path


def sha(data):
    return hashlib.sha256(data).hexdigest()


def compressible(size, seed=1):
    return random.Random(seed).randbytes(size // 4) + b'\0' * (size - size // 4)


def region_folder(tmp_path, name='oberpfalz', version='2026-11-19', manifest=True, group=None):
    folder = tmp_path / 'regions' / name
    write(folder / 'map.pmtiles', b'M' * 3000)
    write(folder / 'places.sqlite', b'P' * 20000)
    write(folder / 'routing.tar', compressible(40000))
    if manifest:
        data = {'version': version}
        if group:
            data['routingGroup'] = group
        (folder / 'manifest.json').write_text(json.dumps(data), encoding='utf-8')
    return folder


def run(tmp_path, *args):
    out = tmp_path / 'out'
    code = tool.main(['--out', str(out), '--package', 'com.example.app'] + [str(a) for a in args])
    return code, out


def entries_of(folder):
    entries, problems = rl.read_descriptor(str(folder))
    assert not problems
    return entries


def test_refuses_without_an_output_folder(capsys):
    with pytest.raises(SystemExit) as stop:
        tool.main(['--map', 'x.pmtiles'])
    assert stop.value.code == 2
    assert '--out' in capsys.readouterr().err


def test_plain_region_dir_gives_the_unified_folder(tmp_path):
    code, out = run(tmp_path, '--region-dir', region_folder(tmp_path))
    assert code == 0
    pack = out / 'carnav-update'
    assert not (pack / 'MANIFEST.json').exists()
    folder = pack / 'oberpfalz'
    assert sorted(os.listdir(folder)) == ['files.json', 'manifest.json', 'map.pmtiles', 'places.sqlite.gz', 'routing.tar.gz']
    manifest = json.loads((folder / 'manifest.json').read_text(encoding='utf-8'))
    assert manifest['version'] == '2026-11-19' and manifest['id'] == 'oberpfalz'
    entries = entries_of(folder)
    assert entries['map.pmtiles']['storage']['encoding'] == 'identity'
    assert entries['routing.tar']['storage']['encoding'] == 'gzip'
    assert entries['routing.tar']['bytes'] == 40000 and entries['routing.tar']['sha256'] == sha(compressible(40000))
    assert gzip.decompress((folder / 'places.sqlite.gz').read_bytes()) == b'P' * 20000
    assert rl.verify_root(str(pack)) == []
    readme = (out / 'README.txt').read_text(encoding='utf-8')
    assert 'com.example.app' in readme and 'cat routing.tar.gz.*' in readme and 'MANIFEST.json' not in readme


def test_gzip_is_deterministic_and_has_no_name_or_mtime(tmp_path):
    folder = region_folder(tmp_path)
    run(tmp_path, '--region-dir', folder)
    data = (tmp_path / 'out' / 'carnav-update' / 'oberpfalz' / 'places.sqlite.gz').read_bytes()
    assert data[3] == 0 and data[4:8] == b'\0\0\0\0'


def test_no_version_is_an_error(tmp_path, capsys):
    code, _ = run(tmp_path, '--region-dir', region_folder(tmp_path, manifest=False))
    assert code == 2 and 'version' in capsys.readouterr().err


def test_explicit_files_need_region_id_and_version(tmp_path, capsys):
    m = write(tmp_path / 'm.pmtiles', b'M' * 100)
    assert run(tmp_path, '--map', m)[0] == 2
    assert run(tmp_path, '--map', m, '--region-id', 'oberbayern')[0] == 2
    code, out = run(tmp_path, '--map', m, '--region-id', 'oberbayern', '--version', '2026-11-19')
    assert code == 0
    assert entries_of(out / 'carnav-update' / 'oberbayern')['map.pmtiles']['bytes'] == 100


def test_no_compress_stores_identity_and_refuses_4_gib(tmp_path):
    code, out = run(tmp_path, '--region-dir', region_folder(tmp_path), '--no-compress')
    assert code == 0
    folder = out / 'carnav-update' / 'oberpfalz'
    assert sorted(os.listdir(folder)) == ['files.json', 'manifest.json', 'map.pmtiles', 'places.sqlite', 'routing.tar']
    folder2 = region_folder(tmp_path, 'big')
    jobs, chargers = tool.collect(tool.make_parser().parse_args(['--out', 'x', '--region-dir', str(folder2)]))
    with pytest.raises(tool.PackError, match='4 GiB'):
        tool.build_pack(jobs, chargers, str(tmp_path / 'o2'), 'p', compress=False, fat32_max=1000)


def test_big_stream_is_split_in_numbered_parts_within_the_layout(tmp_path):
    jobs, chargers = tool.collect(tool.make_parser().parse_args(['--out', 'x', '--region-dir', str(region_folder(tmp_path))]))
    out = tmp_path / 'o'
    tool.build_pack(jobs, chargers, str(out), 'p', part_size=2000, fat32_max=2500)
    folder = out / 'carnav-update' / 'oberpfalz'
    names = sorted(os.listdir(folder))
    assert names.count('map.pmtiles.001') == 1 and 'map.pmtiles.002' in names and 'map.pmtiles' not in names
    assert rl.verify_root(str(out / 'carnav-update'), fat32_max=2500) == []


def test_chargers_go_to_resources_with_a_descriptor(tmp_path):
    ch = write(tmp_path / 'chargers-de.sqlite', b'C' * 500)
    code, out = run(tmp_path, '--chargers', ch)
    assert code == 0
    folder = out / 'carnav-update' / '.resources' / 'chargers'
    assert sorted(os.listdir(folder)) == ['chargers-de.sqlite', 'files.json']
    entries, _ = rl.read_descriptor(str(folder), chargers=True)
    assert entries['chargers-de.sqlite']['kind'] == 'chargers' and entries['chargers-de.sqlite']['storage']['encoding'] == 'identity'
    assert rl.verify_root(str(out / 'carnav-update')) == []


def test_bad_charger_name_is_refused(tmp_path):
    assert run(tmp_path, '--chargers', write(tmp_path / 'bad name.sqlite', b'x'))[0] == 2


def test_regions_root_copies_stored_files_byte_for_byte(tmp_path):
    root = tmp_path / 'share'
    shutil.copytree(FIXTURE, root)
    code, out = run(tmp_path, '--regions-root', root, '--region', 'demo-bw')
    assert code == 0
    for name in ('routing.tar.gz.001', 'routing.tar.gz.002', 'routing.tar.gz.003', 'places.sqlite.gz', 'map.pmtiles'):
        src = root / 'demo-bw' / name
        assert (out / 'carnav-update' / 'demo-bw' / name).read_bytes() == src.read_bytes()
    assert entries_of(out / 'carnav-update' / 'demo-bw') == entries_of(root / 'demo-bw')
    assert not (out / 'carnav-update' / '.resources').exists()


def test_regions_root_all_includes_chargers_only_when_asked_and_ignores_ha_files(tmp_path):
    root = tmp_path / 'share'
    shutil.copytree(FIXTURE, root)
    write(root / 'want.json', '{}')
    write(root / '.devices' / 'x.json', '{}')
    write(root / 'demo-by' / '.store-cache.json', '{}')
    code, out = run(tmp_path, '--regions-root', root)
    assert code == 0
    pack = out / 'carnav-update'
    assert sorted(os.listdir(pack)) == ['demo-bw', 'demo-by']
    assert '.store-cache.json' not in os.listdir(pack / 'demo-by')


def test_part_bigger_than_fat32_is_re_cut_when_copied(tmp_path):
    root = tmp_path / 'share'
    folder = root / 'big'
    write(folder / 'manifest.json', json.dumps({'version': 'v1', 'id': 'big'}))
    rl.store_file(str(write(tmp_path / 'm.pmtiles', b'M' * 900)), str(folder), 'map', part_size=900, fat32_max=900)
    entries = entries_of(folder)
    assert len(entries['map.pmtiles']['storage']['parts']) == 1
    jobs, chargers = tool.collect(tool.make_parser().parse_args(['--out', 'x', '--regions-root', str(root)]))
    out = tmp_path / 'o'
    tool.build_pack(jobs, chargers, str(out), 'p', part_size=400, fat32_max=500)
    new = rl.read_descriptor(str(out / 'carnav-update' / 'big'), fat32_max=500)[0]['map.pmtiles']
    assert [p['bytes'] for p in new['storage']['parts']] == [400, 400, 100]
    assert new['storage']['sha256'] == entries['map.pmtiles']['storage']['sha256']
    assert rl.verify_root(str(out / 'carnav-update'), fat32_max=500) == []


def test_member_region_gets_the_routing_provider_folder(tmp_path):
    root = tmp_path / 'share'
    shutil.copytree(FIXTURE, root)
    code, out = run(tmp_path, '--regions-root', root, '--region', 'demo-by')
    assert code == 0
    pack = out / 'carnav-update'
    assert sorted(os.listdir(pack)) == ['demo-bw', 'demo-by']
    assert sorted(os.listdir(pack / 'demo-bw')) == ['files.json', 'manifest.json', 'routing.tar.gz.001', 'routing.tar.gz.002', 'routing.tar.gz.003']
    assert list(entries_of(pack / 'demo-bw')) == ['routing.tar']
    assert rl.routing_providers(str(pack)) == {'germany': ['demo-bw']}
    code, out2 = run(tmp_path / 'b', '--regions-root', root, '--region', 'demo-by', '--no-with-routing-provider')
    assert code == 0 and os.listdir(out2 / 'carnav-update') == ['demo-by']


def test_two_folders_with_the_same_group_routing_are_refused(tmp_path, capsys):
    a = region_folder(tmp_path, 'alpha', group='germany')
    b = region_folder(tmp_path, 'bravo', group='germany')
    code, _ = run(tmp_path, '--region-dir', a, '--region-dir', b)
    assert code == 2 and 'germany' in capsys.readouterr().err


def test_hashed_legacy_routing_name_sets_the_group(tmp_path):
    folder = tmp_path / 'regions' / 'bw'
    write(folder / 'germany-0123456789abcdef-tiles.tar', compressible(5000))
    write(folder / 'manifest.json', json.dumps({'version': 'v1'}))
    code, out = run(tmp_path, '--region-dir', folder)
    assert code == 0
    pack = out / 'carnav-update' / 'bw'
    assert json.loads((pack / 'manifest.json').read_text())['routingGroup'] == 'germany'
    assert 'routing.tar' in entries_of(pack)


def test_force_replaces_only_layout_owned_names(tmp_path):
    folder = region_folder(tmp_path)
    assert run(tmp_path, '--region-dir', folder)[0] == 0
    pack = tmp_path / 'out' / 'carnav-update'
    write(pack / 'notes.txt', 'keep me')
    write(pack / 'MANIFEST.json', '{}')
    assert run(tmp_path, '--region-dir', folder)[0] == 2  # the region folder exists
    assert run(tmp_path, '--region-dir', folder, '--force')[0] == 0
    assert (pack / 'notes.txt').exists() and not (pack / 'MANIFEST.json').exists()
    assert rl.verify_root(str(pack)) == []


def test_failure_removes_the_half_written_folders(tmp_path, monkeypatch):
    folder = region_folder(tmp_path)

    def boom(*a, **k):
        raise rl.LayoutError('disk on fire')
    monkeypatch.setattr(tool.layout, 'store_file', boom)
    assert run(tmp_path, '--region-dir', folder)[0] == 2
    assert os.listdir(tmp_path / 'out' / 'carnav-update') == []


def test_copy_with_a_damaged_source_part_is_refused(tmp_path, capsys):
    root = tmp_path / 'share'
    shutil.copytree(FIXTURE, root)
    part = root / 'demo-bw' / 'routing.tar.gz.002'
    data = bytearray(part.read_bytes())
    data[3] ^= 1
    part.write_bytes(bytes(data))
    code, out = run(tmp_path, '--regions-root', root, '--region', 'demo-bw')
    assert code == 2 and 'does not match' in capsys.readouterr().err
    assert os.listdir(out / 'carnav-update') == []


def test_bad_part_size_and_level_are_refused(tmp_path):
    with pytest.raises(SystemExit):
        run(tmp_path, '--region-dir', region_folder(tmp_path), '--part-size', '5000')
    with pytest.raises(SystemExit):
        run(tmp_path, '--region-dir', region_folder(tmp_path), '--gzip-level', '0')
