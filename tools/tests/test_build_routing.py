# -*- coding: utf-8 -*-
"""Tests for tools/build_routing.py with stand-in Valhalla tools (small Python scripts behind .cmd wrappers).

Run: python -m pytest tools/tests/test_build_routing.py
"""
import json
import os
import sys

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..'))
sys.path.insert(0, os.path.dirname(__file__))
import build_routing  # noqa: E402
import routing_check  # noqa: E402
from test_routing_check import extract  # noqa: E402

pytestmark = pytest.mark.skipif(os.name != 'nt', reason='the stand-in tools are .cmd wrappers')


def fake_tools(tmp_path, levels):
    """valhalla_build_config prints a config with hierarchy OFF (the trap); valhalla_build_extract writes an extract
    with the given tile levels to mjolnir.tile_extract of the config it is given; valhalla_build_tiles logs its args."""
    bin_dir = tmp_path / 'bin'
    bin_dir.mkdir()
    helper = os.path.join(os.path.dirname(__file__), 'test_routing_check.py')
    scripts = {
        'valhalla_build_config': (
            "import json, sys\n"
            "a = sys.argv[1:]\n"
            "print(json.dumps({'mjolnir': {'tile_dir': a[a.index('--mjolnir-tile-dir') + 1],"
            " 'tile_extract': a[a.index('--mjolnir-tile-extract') + 1], 'hierarchy': False, 'shortcuts': False}}))\n"),
        'valhalla_build_tiles': (
            "import sys, json\n"
            "print('tiles', sys.argv[1:])\n"
            "assert '-e' not in sys.argv and '-s' not in sys.argv\n"),
        'valhalla_build_extract': (
            "import sys, json, importlib.util, pathlib\n"
            "cfg = json.load(open(sys.argv[sys.argv.index('-c') + 1]))\n"
            "spec = importlib.util.spec_from_file_location('h', %r)\n"
            "h = importlib.util.module_from_spec(spec); spec.loader.exec_module(h)\n"
            "h.extract(pathlib.Path(cfg['mjolnir']['tile_extract']), %r)\n" % (helper, levels)),
    }
    for name, code in scripts.items():
        (bin_dir / (name + '.py')).write_text(code, encoding='utf-8')
        (bin_dir / (name + '.cmd')).write_text('@"%s" "%%~dp0%s.py" %%*\n' % (sys.executable, name), encoding='utf-8')
    return str(bin_dir)


def test_the_tool_folders_are_put_in_front_of_path(tmp_path):
    env = build_routing.tool_env({'a': str(tmp_path / 'x' / 'a.exe'), 'b': str(tmp_path / 'x' / 'b.exe'),
                                  'c': str(tmp_path / 'y' / 'c.exe')})
    parts = env['PATH'].split(os.pathsep)
    assert parts[:2] == [str(tmp_path / 'x'), str(tmp_path / 'y')]


def test_a_good_build_forces_the_hierarchy_and_ships_the_checked_file(tmp_path):
    pbf = tmp_path / 'germany.osm.pbf'
    pbf.write_bytes(b'pbf')
    out = tmp_path / 'packs' / 'germany-tiles.tar'
    path, sha, info = build_routing.build([str(pbf)], str(tmp_path / 'work'), str(out), bin_dir=fake_tools(tmp_path, [0, 1, 2]))
    assert path == str(out) and out.is_file() and len(sha) == 64
    config = json.loads((tmp_path / 'work' / 'valhalla.json').read_text(encoding='utf-8'))
    assert config['mjolnir']['hierarchy'] is True and config['mjolnir']['shortcuts'] is True
    assert {k: v['tiles'] for k, v in info['levels'].items()} == {0: 1, 1: 1, 2: 1}
    assert not (tmp_path / 'work' / 'tiles').exists()  # temporary tiles removed after a good build


def test_a_flat_result_is_refused_and_not_shipped(tmp_path):
    pbf = tmp_path / 'germany.osm.pbf'
    pbf.write_bytes(b'pbf')
    out = tmp_path / 'packs' / 'germany-tiles.tar'
    with pytest.raises(routing_check.RoutingCheckError, match='hierarchy'):
        build_routing.build([str(pbf)], str(tmp_path / 'work'), str(out), bin_dir=fake_tools(tmp_path, [2, 2, 2]))
    assert not out.exists()


def test_old_tiles_in_the_work_folder_need_force(tmp_path):
    pbf = tmp_path / 'g.osm.pbf'
    pbf.write_bytes(b'pbf')
    old = tmp_path / 'work' / 'tiles' / '2'
    old.mkdir(parents=True)
    (old / 'x.gph').write_bytes(b'old')
    bins = fake_tools(tmp_path, [0, 1, 2])
    with pytest.raises(build_routing.BuildError, match='--force'):
        build_routing.build([str(pbf)], str(tmp_path / 'work'), str(tmp_path / 'o.tar'), bin_dir=bins)
    build_routing.build([str(pbf)], str(tmp_path / 'work'), str(tmp_path / 'o.tar'), bin_dir=bins, force=True)
    assert (tmp_path / 'o.tar').is_file()
