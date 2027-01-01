#!/usr/bin/env python3
"""Verify whole directed paths before shipping city platform UUIDs to Android."""

import argparse
import gzip
import json
import math
import os
from pathlib import Path
import tempfile
from urllib.request import HTTPRedirectHandler, Request, build_opener
from uuid import UUID

from build_catalog import DEFAULT_OUTPUT as CATALOG, distance


HERE = Path(__file__).resolve().parent
API = "https://api.moscowapp.mos.ru/v8.2/route_v3/"


class DirectOnly(HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


def uid(value):
    if not isinstance(value, str) or str(UUID(value)) != value.lower() or UUID(value).int == 0:
        raise ValueError(f"Bad UUID {value!r}")
    return value.lower()


def fetch_route(route_id):
    req = Request(API + uid(route_id), headers={"Accept": "application/json", "Cache-Control": "no-cache"})
    with build_opener(DirectOnly()).open(req, timeout=12) as response:
        raw = response.read(4 * 1024 * 1024 + 1)
        if response.status != 200 or len(raw) > 4 * 1024 * 1024:
            raise ValueError(f"Bad response for {route_id}")
        return json.loads(raw)


def offline_reader(path):
    """Read an array of complete route_v3 responses, one per route."""
    data = json.loads(path.read_text(encoding="utf-8-sig"))
    if not isinstance(data, list):
        raise ValueError("routes.json must be an array of route_v3 responses")
    by_id = {uid(route["id"]): route for route in data}
    if len(by_id) != len(data):
        raise ValueError("Duplicate route UUID in routes.json")
    return by_id.__getitem__


def resolve(node, stops):
    lat, lon = node["lat"], node["lon"]
    if (any(type(value) not in (int, float) or not math.isfinite(value) for value in (lat, lon))
            or not (-90 <= lat <= 90 and -180 <= lon <= 180)):
        raise ValueError(f"Invalid coordinates at {node['id']}")
    # Check all nearby platforms, even those not on this route. The expected
    # code must be the only match, rather than merely the closest point.
    candidates = [s[0] for s in stops if abs(s[2] - lat) <= 0.00002
                  and distance((lat, lon), s[2:4]) <= 2.0]
    if len(candidates) != 1:
        raise ValueError(f"Expected one platform within 2 m of {node['id']}, got {candidates}")
    return candidates[0]


def make_bindings(catalog, verified, read_route):
    if catalog["date"] != verified["date"]:
        raise ValueError("Catalog date differs from verified paths")
    catalog_paths = {(num, tuple(seq)) for num, seq in catalog["routes"]}
    wanted = {}
    seen_paths = set()
    for number, rid, pid, codes in verified["routes"]:
        rid, pid = uid(rid), uid(pid)
        if not codes or any(type(c) is not int or c <= 0 for c in codes):
            raise ValueError(f"Invalid stop codes on {pid}")
        if (number, tuple(codes)) not in catalog_paths or pid in seen_paths:
            raise ValueError(f"Missing catalog path or duplicate UUID on {pid}")
        seen_paths.add(pid)
        wanted.setdefault(rid, {})[pid] = (number, codes)
    if not wanted:
        raise ValueError("No verified routes")

    bindings, reverse, paths = {}, {}, []
    for rid, expected in wanted.items():
        reply = read_route(rid)
        if uid(reply["id"]) != rid or reply["type"] != "bus":
            raise ValueError(f"Unexpected route for {rid}")
        actual = {}
        for direction in reply["directions"]:
            for path in direction["routePaths"]:
                pid = uid(path["id"])
                if pid in actual:
                    raise ValueError(f"Repeated path UUID {pid}")
                actual[pid] = path["stops"]
        if actual.keys() != expected.keys():
            raise ValueError(f"Changed or missing direction for {rid}")
        for pid, (number, codes) in expected.items():
            if str(reply["number"]) != number:
                raise ValueError(f"Unexpected line number for {rid}")
            nodes = actual[pid]
            if len(nodes) != len(codes) or any(type(n["num"]) is not int for n in nodes):
                raise ValueError(f"Invalid path length or positions on {pid}")
            ordered = sorted(nodes, key=lambda n: n["num"])
            for pos, (node, code) in enumerate(zip(ordered, codes), 1):
                if node["num"] != pos or resolve(node, catalog["stops"]) != code:
                    raise ValueError(f"Wrong order or stop at {pid} position {pos}, expected {code}")
                point = uid(node["id"])
                if bindings.setdefault(code, point) != point or reverse.setdefault(point, code) != code:
                    raise ValueError(f"Conflicting UUID for platform {code}")
            paths.append([number, pid, codes])
    return {**{str(k): bindings[k] for k in sorted(bindings)}, "paths": paths}


def update(catalog_path, verified_path, read_route, output):
    catalog = json.loads(gzip.decompress(catalog_path.read_bytes()))
    verified = json.loads(verified_path.read_text(encoding="utf-8-sig"))
    result = make_bindings(catalog, verified, read_route)
    payload = (json.dumps(result, indent=2, ensure_ascii=False) + "\n").encode()
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=output.parent, delete=False) as out:
        out.write(payload)
    try:
        os.replace(out.name, output)
    finally:
        Path(out.name).unlink(missing_ok=True)
    print(f"{len(result)-1} platform UUIDs, {len(result['paths'])} verified paths")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument("--routes", type=Path, help="Local JSON array of route_v3 responses")
    source.add_argument("--online", action="store_true", help="Fetch one response per known route UUID")
    parser.add_argument("--catalog", type=Path, default=CATALOG)
    parser.add_argument("--verified", type=Path, default=HERE / "verified_paths.json")
    parser.add_argument("--output", type=Path, default=CATALOG.parent / "bindings.json")
    args = parser.parse_args()
    reader = fetch_route if args.online else offline_reader(args.routes)
    update(args.catalog, args.verified, reader, args.output)


if __name__ == "__main__":
    main()
