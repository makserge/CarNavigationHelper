# -*- coding: utf-8 -*-
"""Tests for tools/routing_routes.py with a stand-in router (no Valhalla needed).

Run: python -m pytest tools/tests/test_routing_routes.py
"""
import json
import os
import sys

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..'))
import routing_routes  # noqa: E402


class FakeActor:
    def __init__(self, fail_for=()):
        self.fail_for = fail_for

    def route(self, request):
        loc = json.loads(request)["locations"]
        if any(abs(loc[1]["lat"] - lat) < 1e-6 for lat in self.fail_for):
            raise RuntimeError("No path could be found for input")
        return json.dumps({"trip": {"summary": {"length": 123.4, "time": 7200}}})


def test_all_routes_found(capsys):
    results = routing_routes.run("x.tar", actor_factory=lambda tar: FakeActor())
    assert len(results) == len(routing_routes.ROUTES)
    assert all(error is None and km == 123.4 and hours == 2.0 for _, km, hours, error in results)


def test_a_failing_route_is_reported_and_the_others_still_run():
    results = routing_routes.run("x.tar", actor_factory=lambda tar: FakeActor(fail_for=(53.5511,)))
    failed = [name for name, _, _, error in results if error]
    assert failed == ["Regensburg -> Hamburg"]
    assert sum(1 for r in results if r[3] is None) == len(routing_routes.ROUTES) - 1
