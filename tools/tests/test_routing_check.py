# -*- coding: utf-8 -*-
"""Tests for tools/routing_check.py and the routing check of the pack tools, on tiny synthetic tile extracts.

Run: python -m pytest tools/tests/test_routing_check.py
"""
import io
import json
import os
import struct
import sys
import tarfile

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..'))
import build_region_pack  # noqa: E402
import make_usb_pack  # noqa: E402
import routing_check  # noqa: E402


def tile_id(level, index):
    return level | (index << 3)


def extract(path, levels, pax_index=False, cut=0):
    """A tar like valhalla_build_extract writes: index.bin first, then one .gph per tile. levels: list of tile levels."""
    tiles = [(lvl, 1000 + i, bytes([65 + lvl]) * (700 + 100 * i)) for i, lvl in enumerate(levels)]
    buf = io.BytesIO()
    fmt = tarfile.PAX_FORMAT if pax_index else tarfile.USTAR_FORMAT
    with tarfile.open(fileobj=buf, mode='w', format=fmt) as tar:
        # first pass to learn the data offsets: index.bin has a fixed size, so its layout does not change
        index_size = 16 * len(tiles)
        info = tarfile.TarInfo('index.bin')
        info.size = index_size
        if pax_index:
            info.pax_headers = {'comment': 'x' * 10}
        tar.addfile(info, io.BytesIO(b'\0' * index_size))
        offsets = []
        for lvl, idx, data in tiles:
            ti = tarfile.TarInfo('%d/000/%03d.gph' % (lvl, idx))
            ti.size = len(data)
            header_pos = buf.tell()
            tar.addfile(ti, io.BytesIO(data))
            offsets.append(header_pos + 512)
    raw = bytearray(buf.getvalue())
    with tarfile.open(fileobj=io.BytesIO(bytes(raw))) as tar:  # where index.bin's data really starts (pax aware)
        members = tar.getmembers()
        start = members[0].offset_data
        offsets_read = [m.offset_data for m in members[1:]]
    index = b''.join(struct.pack('<QII', off, tile_id(lvl, idx), len(data))
                     for off, (lvl, idx, data) in zip(offsets_read, tiles))
    raw[start:start + index_size] = index
    if cut:
        raw = raw[:cut]
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(bytes(raw))
    return str(path)


def test_an_extract_with_all_three_levels_passes(tmp_path):
    info = routing_check.check(extract(tmp_path / 'ok.tar', [0, 1, 2, 2, 2]))
    assert info['tiles'] == 5
    assert {k: v['tiles'] for k, v in info['levels'].items()} == {0: 1, 1: 1, 2: 3}
    assert 'highways' in routing_check.describe(info)


def test_a_flat_extract_without_the_hierarchy_is_refused(tmp_path):
    with pytest.raises(routing_check.RoutingCheckError, match='no level 0 .highways. and no level 1'):
        routing_check.check(extract(tmp_path / 'flat.tar', [2, 2, 2]))
    with pytest.raises(routing_check.RoutingCheckError, match='no level 1'):
        routing_check.check(extract(tmp_path / 'nol1.tar', [0, 2]))


def test_a_pax_header_before_index_bin_is_read(tmp_path):
    assert routing_check.check(extract(tmp_path / 'pax.tar', [0, 1, 2], pax_index=True))['tiles'] == 3


def test_not_an_extract_and_a_truncated_copy_are_refused(tmp_path):
    other = tmp_path / 'other.tar'
    with tarfile.open(other, 'w') as tar:
        data = b'hello'
        ti = tarfile.TarInfo('readme.txt')
        ti.size = len(data)
        tar.addfile(ti, io.BytesIO(data))
    with pytest.raises(routing_check.RoutingCheckError, match='no index.bin'):
        routing_check.check(str(other))
    junk = tmp_path / 'junk.tar'
    junk.write_bytes(b'R' * 4000)
    with pytest.raises(routing_check.RoutingCheckError):
        routing_check.check(str(junk))
    full = extract(tmp_path / 'full.tar', [0, 1, 2])
    with tarfile.open(full) as tar:
        last_tile_start = tar.getmembers()[-1].offset_data
    cut = extract(tmp_path / 'cut.tar', [0, 1, 2], cut=last_tile_start + 10)  # the copy ends inside the last tile
    with pytest.raises(routing_check.RoutingCheckError, match='past the end'):
        routing_check.check(cut)


def test_the_cli_exit_code(tmp_path, capsys):
    assert routing_check.main([extract(tmp_path / 'ok.tar', [0, 1, 2])]) == 0
    assert routing_check.main([extract(tmp_path / 'flat.tar', [2, 2])]) == 1
    assert 'NOT USABLE' in capsys.readouterr().err


def test_make_usb_pack_refuses_a_flat_routing_file(tmp_path, capsys):
    flat = extract(tmp_path / 'src' / 'germany-0123456789abcdef-tiles.tar', [2, 2, 2])
    out = tmp_path / 'out'
    assert make_usb_pack.main(['--out', str(out), '--package', 'com.example.app', '--version', '2026-11',
                               '--routing', flat]) == 2
    assert 'hierarchy' in capsys.readouterr().err
    assert not (out / 'carnav-update').exists()
    # explicitly allowed
    assert make_usb_pack.main(['--out', str(out), '--package', 'com.example.app', '--version', '2026-11',
                               '--routing', flat, '--skip-routing-check']) == 0
    good = extract(tmp_path / 'src2' / 'germany-89abcdef01234567-tiles.tar', [0, 1, 2])
    assert make_usb_pack.main(['--out', str(tmp_path / 'out2'), '--package', 'com.example.app', '--version', '2026-11',
                               '--routing', good]) == 0
    folder = tmp_path / 'out2' / 'carnav-update' / 'germany'  # routing-only folder of the group
    assert json.loads((folder / 'manifest.json').read_text(encoding='utf-8'))['routingGroup'] == 'germany'
    assert 'routing.tar' in json.loads((folder / 'files.json').read_text(encoding='utf-8'))['files']


def test_build_region_pack_refuses_a_flat_routing_file(tmp_path, capsys):
    flat = extract(tmp_path / 'src' / 't.tar', [2, 2])
    assert build_region_pack.main(['--id', 'demo', '--name', 'Demo', '--out', str(tmp_path / 'o'), '--routing', flat]) == 2
    assert 'hierarchy' in capsys.readouterr().err
    good = extract(tmp_path / 'src' / 'g.tar', [0, 1, 2])
    assert build_region_pack.main(['--id', 'demo', '--name', 'Demo', '--out', str(tmp_path / 'o'), '--routing', good]) == 0
