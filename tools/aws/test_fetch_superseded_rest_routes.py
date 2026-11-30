"""Tests for fetch_superseded_rest_routes.

Run with: pytest tools/aws -q  (or: make aws-data-test)
"""
from __future__ import annotations

import json

import pytest

import fetch_superseded_rest_routes as f

CHOSEN = f.SUPERSEDED
SPEC = {"things": {"botocore": "1.2.3", "apiVersion": "2020-01-01", "operations": ("ListThings",)}}
URL = "https://raw.githubusercontent.com/boto/botocore/1.2.3/botocore/data/things/2020-01-01/service-2.json"


def served(method: str = "GET", uri: str = "/things", **members: dict) -> str:
    return json.dumps({
        "operations": {"ListThings": {"http": {"method": method, "requestUri": uri},
                                      "input": {"shape": "ListThingsRequest"}}},
        "shapes": {"ListThingsRequest": {"type": "structure", "members": members}},
    })


QUERY = {"NextToken": {"location": "querystring", "locationName": "nextToken"}, "Filter": {}}


@pytest.fixture(autouse=True)
def spec(monkeypatch):
    monkeypatch.setattr(f, "SUPERSEDED", SPEC)


def test_a_route_is_the_tagged_models_method_uri_and_query_members():
    models = f.build({URL: served(**QUERY)})["models"]
    assert models == {"things": {"botocore": "1.2.3", "apiVersion": "2020-01-01", "page": URL, "operations": {
        "ListThings": {"method": "GET", "requestUri": "/things", "located": {"NextToken": "?nextToken"}}}}}


@pytest.mark.parametrize("uri,member", [
    ("/owners/{owner}/things", {"Owner": {"location": "uri", "locationName": "owner"}}),
    ("/things", {"Trace": {"location": "header", "locationName": "x-trace"}}),
])
def test_a_member_in_the_path_or_a_header_is_refused(uri, member):
    # An alternative route locates a member in the query or the body alone: one dropped here would be read from
    # where the current route has it.
    with pytest.raises(ValueError, match="cannot locate"):
        f.read_route(json.loads(served(uri=uri, **member)), "ListThings")


def test_an_operation_the_tagged_model_lacks_fails_closed(tmp_path, monkeypatch):
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "routes.json")
    assert f.main([], lambda url: json.dumps({"operations": {}})) == 2
    assert not (tmp_path / "routes.json").exists()


def test_verification_detects_a_changed_route_and_ignores_the_retrieval_date(tmp_path, monkeypatch):
    output = tmp_path / "routes.json"
    monkeypatch.setattr(f, "OUTPUT", output)
    assert f.main([], lambda url: served(**QUERY)) == 0
    source = json.loads(output.read_text())
    assert source["_source"]["pages"] == [URL]
    source["_source"]["retrieved"] = "2000-01-01"
    output.write_text(json.dumps(source))
    assert f.main(["--verify"], lambda url: served(**QUERY)) == 0
    assert f.main(["--verify"], lambda url: served(method="POST", **QUERY)) == 1


def test_the_vendored_source_holds_the_operations_of_the_release_this_file_names():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))["models"]
    assert {name: (model["botocore"], model["apiVersion"], tuple(sorted(model["operations"])))
            for name, model in vendored.items()} \
        == {name: (spec["botocore"], spec["apiVersion"], tuple(sorted(spec["operations"])))
            for name, spec in CHOSEN.items()}
