#!/usr/bin/env python3
"""Vendor the REST routes an earlier botocore release gave operations into
tools/aws/sources/superseded-rest-routes.json, a source of regen_rest_routes.py.

A model can move an operation to another route while the service, and Floci, keep serving the earlier one for the
SDKs built before the move. The current model no longer describes that route, so it is read from the model of the
last botocore release that had it (`SUPERSEDED`), at that release's tag: its HTTP method, its request URI, and where
the request carries each member its body does not. Which operations and which release is Floci's choice and stays in
this file; nothing of a route is typed by hand. A route that carries a member in its path or a header is refused,
the generated alternatives having no way to locate one there.

Run from anywhere in the repo:
    python3 tools/aws/fetch_superseded_rest_routes.py            # online: rewrite the vendored file in place
    python3 tools/aws/fetch_superseded_rest_routes.py --verify   # online: exit 1 when the tagged models give other routes
"""
from __future__ import annotations

import argparse
import json
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/superseded-rest-routes.json"
MODEL_URL = "https://raw.githubusercontent.com/boto/botocore/{botocore}/botocore/data/{model}/{apiVersion}/service-2.json"

# botocore model -> the last release whose model gave these operations the route Floci still serves.
# Amazon SES v2 listed its identities and configuration sets with a GET until botocore 1.43.105 moved both to a POST
# that carries a filter; SES still answers the GETs, and so do Floci's controllers.
SUPERSEDED: dict[str, dict] = {
    "sesv2": {
        "botocore": "1.43.104",
        "apiVersion": "2019-09-27",
        "operations": ("ListConfigurationSets", "ListEmailIdentities"),
    },
}


def model_url(model: str, spec: dict) -> str:
    return MODEL_URL.format(botocore=spec["botocore"], model=model, apiVersion=spec["apiVersion"])


def read_route(model: dict, operation: str) -> dict:
    """The operation's route in the model: its method, its request URI, and each member a request carries outside
    its body, by the query parameter that carries it. A member in the path or a header is refused: an alternative
    route locates a member in the query or the body alone, and one it cannot locate would be read from where the
    current route has it, so the request would be checked on another resource, or on none."""
    definition = model.get("operations", {}).get(operation)
    if definition is None:
        raise ValueError(f"the model has no {operation}")
    http = definition.get("http", {})
    if not http.get("method") or not str(http.get("requestUri", "")).startswith("/"):
        raise ValueError(f"{operation} has no HTTP method or request URI")
    located = {}
    shape = definition.get("input", {}).get("shape")
    for member, declared in sorted(model.get("shapes", {}).get(shape, {}).get("members", {}).items()):
        location = declared.get("location")
        if location == "querystring":
            located[member] = "?" + declared["locationName"]
        elif location is not None:
            raise ValueError(f"{operation} carries {member} in its {location}, which an alternative route cannot "
                             f"locate")
    return {"method": http["method"], "requestUri": http["requestUri"], "located": located}


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def build(pages: dict[str, str]) -> dict:
    models = {}
    for name, spec in SUPERSEDED.items():
        url = model_url(name, spec)
        model = json.loads(pages[url])
        models[name] = {
            "botocore": spec["botocore"],
            "apiVersion": spec["apiVersion"],
            "page": url,
            "operations": {operation: read_route(model, operation) for operation in sorted(spec["operations"])},
        }
    return {
        "_source": {"fetcher": "tools/aws/fetch_superseded_rest_routes.py",
                    "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
                    "pages": [model_url(name, spec) for name, spec in SUPERSEDED.items()]},
        "models": models,
    }


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    return vendored.get("models") != build(pages)["models"]


def fetch_all(fetch=None) -> tuple[dict[str, str]]:
    fetch = fetch or fetch_url
    return ({url: fetch(url) for url in (model_url(name, spec) for name, spec in SUPERSEDED.items())},)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--verify", action="store_true",
                        help="online: exit 1 when the tagged models give other routes than the vendored")
    args = parser.parse_args(argv)
    try:
        pages, = fetch_all(fetch)
        result = build(pages)
        if args.verify:
            if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), pages):
                print("error: the superseded REST routes changed; rerun tools/aws/fetch_superseded_rest_routes.py",
                      file=sys.stderr)
                return 1
        else:
            OUTPUT.write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
    except (OSError, ValueError) as error:
        print(f"error: could not read the superseded REST routes ({error})", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
