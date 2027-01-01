#!/usr/bin/env python3
"""Build the offline Moscow bus catalog from data.mos.ru bulk exports. Python 3.10+."""

import argparse
from array import array
from collections import Counter, defaultdict
from contextlib import contextmanager
import csv
from datetime import date, datetime
import gzip
import io
import json
import math
import os
from pathlib import Path
import re
import tempfile
from zipfile import ZipFile


ROOT = Path(__file__).resolve().parents[1]
DEFAULT_OUTPUT = ROOT / "app/src/main/assets/catalog.json.gz"


@contextmanager
def payload(path):
    if path.suffix.casefold() == ".zip":
        with ZipFile(path) as z:
            member, = [f for f in z.infolist()
                       if f.filename.lower().endswith((".json", ".csv"))]
            with z.open(member) as f:
                yield f, member.filename
    else:
        with path.open("rb") as f:
            yield f, path.name


def json_array(stream):
    """Parse one top-level array without loading the schedule into memory."""
    decoder = json.JSONDecoder()
    buf, pos, state = "", 0, "start"
    while True:
        chunk = stream.read(1024 * 1024)
        buf = buf[pos:] + chunk
        pos = 0
        while pos < len(buf):
            ch = buf[pos]
            if ch.isspace():
                pos += 1
                continue
            if state == "start" and ch == "[":
                state = "first"
            elif state in ("first", "item") and ch == "{":
                try:
                    row, pos = decoder.raw_decode(buf, pos)
                except json.JSONDecodeError:
                    if not chunk or len(buf) - pos > 8 * 1024 * 1024:
                        raise
                    break
                yield row
                state = "comma"
                continue
            elif state == "comma" and ch == ",":
                state = "item"
            elif state in ("first", "comma") and ch == "]":
                state = "done"
            else:
                raise ValueError(f"Unexpected JSON at {buf[pos:pos+50]!r}")
            pos += 1
        if not chunk:
            if state != "done":
                raise ValueError("Incomplete JSON export")
            return


def rows(path):
    with payload(path) as (raw, name):
        if name.lower().endswith(".json"):
            with io.TextIOWrapper(raw, encoding="utf-8-sig") as src:
                yield from json_array(src)
        else:
            with io.BufferedReader(raw) as buffered:
                sample = buffered.peek(4096)
                try:
                    sample.decode("utf-8-sig")
                    encoding = "utf-8-sig"
                except UnicodeDecodeError:
                    encoding = "cp1251"
                delim = ";" if b";" in sample.partition(b"\n")[0] else ","
                with io.TextIOWrapper(buffered, encoding=encoding, newline="") as src:
                    reader = csv.DictReader(src, delimiter=delim)
                    for i, row in enumerate(reader):
                        # Some Moscow CSVs put Russian labels under the field names.
                        if i == 0 and not str(row.get("global_id", "1")).isdigit():
                            continue
                        yield row


def export_date(path):
    with payload(path) as (_, name):
        match = re.search(r"(\d{2}-\d{2}-\d{4})[.]", name)
        if not match:
            raise ValueError("Use --date YYYY-MM-DD for files without a date")
        return datetime.strptime(match[1], "%d-%m-%Y").date()


def distance(a, b):
    """Local equirectangular approximation, meters. Inputs are lat/lon pairs."""
    lat, lon = a
    y, x = b
    return 111195 * math.hypot(lat - y, (lon - x) * math.cos(math.radians((lat + y) / 2)))


def label_key(name):
    text = name.casefold().replace("\u0451", "е")
    text = re.sub(r"\b(?:улица|ул)\b[.]?", "ул", text)
    text = re.sub(r"\b(?:проспект|просп)\b[.]?", "просп", text)
    return re.sub(r"[^\w]+", " ", text).strip()


def prepare_stops(path):
    # Keep every physical boarding point. Nearby platforms with the same name
    # get one search result, but routing and arrivals still use their own IDs.
    by_label = defaultdict(list)
    items = {}
    for r in rows(path):
        if "Автобус" not in (r["TransportType"] or []):
            continue
        sid = int(r["stop_id"])
        name = " ".join(r["stop_name"].split()).replace("\u0451", "е").replace("\u0401", "Е")
        geom = r["geodata_center"]
        if isinstance(geom, str):
            geom = json.loads(geom)
        lon, lat = map(float, geom["coordinates"])
        if sid in items or sid <= 0 or not name or not (53 < lat < 58 and 30 < lon < 42):
            raise ValueError(f"Invalid or duplicate stop {sid}")
        items[sid] = [sid, name, lat, lon]
        by_label[label_key(name)].append(sid)
    if not items:
        raise ValueError("Empty bus stop catalog")
    for name, ids in by_label.items():
        # Bound group diameter, so a chain of neighboring stops can't merge
        # far-away places. Rail interchanges can span a large square.
        radius = 600 if name.startswith(("метро ", "мцд ", "мцк ")) else 350
        groups = []
        for sid in sorted(ids):
            loc = items[sid][2:4]
            for group in groups:
                if all(distance(loc, items[k][2:4]) <= radius for k in group):
                    group.append(sid)
                    break
            else:
                groups.append([sid])
        for group in groups:
            for sid in group:
                items[sid].append(group[0])
    return dict(sorted(items.items()))


def schedule_rows(path):
    """The large 60661 export from Moscow is a semicolon-delimited CSV."""
    with payload(path) as (raw, name):
        if name.lower().endswith(".csv"):
            with io.TextIOWrapper(raw, encoding="utf-8-sig", newline="") as src:
                reader = csv.reader(src, delimiter=";")
                header = next(reader)
                trip, point, pos = [header.index(k) for k in ("Trip code", "Stop code", "Number stop")]
                for i, row in enumerate(reader):
                    if i == 0 and not row[0].isdigit():
                        continue
                    yield row[trip], int(row[point]), int(row[pos])
        else:
            with io.TextIOWrapper(raw, encoding="utf-8-sig") as src:
                for row in json_array(src):
                    yield str(row["trip_id"]), int(row["stop_id"]), int(row["stop_sequence"])


def active_services(calendar, stamp):
    """Keep weekday and weekend routes within the current service period."""
    today = stamp.strftime("%Y%m%d")
    weekdays = "monday tuesday wednesday thursday friday saturday sunday".split()
    return {str(r["service_id"]) for r in calendar
            if str(r["start_date"]) <= today <= str(r["end_date"])
            and any(int(r[d]) == 1 for d in weekdays)}


def service_keys(trips, lines, active):
    # Validate that the observed trip ID convention still holds before using
    # its route/service prefix for trips absent from the smaller 60665 export.
    known = {}
    for r in trips:
        rid, service, trip = map(str, (r["route_id"], r["service_id"], r["trip_id"]))
        if trip.split("_", 2)[:2] != [rid, service]:
            raise ValueError(f"Unrecognized trip convention for {trip}")
        if rid in lines and service in active:
            known[trip] = (rid, service)
    if not known:
        raise ValueError("No current bus trips match routes and calendars")
    return known


def directed_paths(times, known, active, lines, stops):
    """Preserve sequences by trip. Recover only unbranched, witnessed segments.

    The published schedule includes many incomplete trips. A missing row does
    not make two nonconsecutive stops neighbors. To recover a path, require
    each transition between consecutive positions to exist on a real trip of
    the same route and calendar. Never connect different service periods.
    """
    fragments = defaultdict(lambda: array("Q"))
    stats = Counter()
    for trip, point, pos in times:
        if not (0 < pos < 2**32 and 0 < point < 2**32):
            raise ValueError(f"Invalid stop position on {trip}")
        fragments[trip].append((pos << 32) | point)
    stats["scheduled_trips"] = len(fragments)
    routes = set()
    links = defaultdict(lambda: defaultdict(set))
    starts = defaultdict(set)
    for trip, encoded in fragments.items():
        service_key = known.get(trip)
        if service_key is None:
            pieces = trip.split("_")
            if len(pieces) != 4 or pieces[0] not in lines or pieces[1] not in active:
                stats["inactive_or_nonbus"] += 1
                continue
            service_key = pieces[0], pieces[1]
        rid, _ = service_key
        seq = sorted(encoded)
        ids = tuple(x & 0xFFFFFFFF for x in seq)
        positions = [x >> 32 for x in seq]
        if any(s not in stops for s in ids):
            stats["unknown_point"] += 1
            continue
        if len(set(positions)) != len(positions):
            stats["duplicate_positions"] += 1
            continue
        if trip in known and len(set(ids)) >= 2 and positions[0] == 1 and positions[-1] == len(ids):
            routes.add((rid, ids))
        if positions[0] == 1:
            starts[service_key].add(seq[0])
        graph = links[service_key]
        for i in range(len(seq) - 1):
            # An empty set records evidence that this isn't a terminus.
            following = graph[seq[i]]
            if positions[i + 1] == positions[i] + 1:
                following.add(seq[i + 1])
    stats["direct_paths"] = len(routes)
    stats["direct_lines"] = len({rid for rid, _ in routes})
    for key, heads in starts.items():
        rid, _ = key
        graph = links[key]
        for head in heads:
            node = head
            chain = [node & 0xFFFFFFFF]
            while node in graph and len(graph[node]) == 1:
                node = next(iter(graph[node]))
                chain.append(node & 0xFFFFFFFF)
            if node in graph:
                stats["ambiguous_or_gapped"] += 1
                continue
            if len(set(chain)) >= 2:
                routes.add((rid, tuple(chain)))
    stats["all_paths"] = len(routes)
    stats["all_lines"] = len({rid for rid, _ in routes})
    print(dict(stats))
    return {(lines[rid], ids) for rid, ids in routes}


def bus_routes(folder, stamp, stops):
    lines = {str(r["route_id"]): str(r["route_short_name"]).strip().removeprefix("З-")
             for r in rows(folder / "60664JSON.zip") if int(r["route_type"]) == 3}
    active = active_services(rows(folder / "60666JSON.zip"), stamp)
    known = service_keys(rows(folder / "60665JSON.zip"), lines, active)
    return directed_paths(schedule_rows(folder / "60661CSV.zip"), known, active, lines, stops)


def apply_verified(paths, source, stamp):
    verified = json.loads(source.read_text(encoding="utf-8"))
    if verified["date"] != stamp.isoformat():
        raise ValueError("Only use verified route overrides for the matching snapshot date")
    explicit = {(number, tuple(ids)) for number, _, _, ids in verified["routes"]}
    numbers = {n for n, _ in explicit}
    return {(n, seq) for n, seq in paths if n not in numbers} | explicit


def write_catalog(dest, stamp, stops, routes):
    unique = set()
    for number, sequence in routes:
        if not str(number).strip() or len(set(sequence)) < 2:
            raise ValueError(f"Empty route {number}")
        unknown = set(sequence) - stops.keys()
        if unknown:
            raise ValueError(f"Route {number} references missing stops {sorted(unknown)}")
        unique.add((str(number), tuple(map(int, sequence))))
    result = {"date": stamp.isoformat(), "stops": list(stops.values()),
              "routes": sorted(unique)}
    data = json.dumps(result, ensure_ascii=False, separators=(",", ":"), allow_nan=False)
    encoded = data.encode("utf-8")
    packed = gzip.compress(encoded, compresslevel=9, mtime=0)
    dest.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=dest.parent, delete=False) as out:
        out.write(packed)
    try:
        os.replace(out.name, dest)
    finally:
        Path(out.name).unlink(missing_ok=True)
    print(f"{stamp}: {len(stops)} stops, {len(set(s[4] for s in stops.values()))} groups, "
          f"{len(set(n for n, _ in unique))} lines, {len(unique)} directed paths, "
          f"{len(set(i for _, seq in unique for i in seq))} stops on paths, "
          f"{len(encoded)} bytes JSON, {len(packed)} bytes gzip")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path, help="directory with the five data.mos.ru ZIP exports")
    parser.add_argument("--output", type=Path, default=DEFAULT_OUTPUT)
    parser.add_argument("--date", type=date.fromisoformat, help="service date YYYY-MM-DD")
    parser.add_argument("--verified", type=Path, help="checked per-line paths for this snapshot")
    args = parser.parse_args()
    stamp = args.date or export_date(args.folder / "60661CSV.zip")
    stops = prepare_stops(args.folder / "60662JSON.zip")
    routes = bus_routes(args.folder, stamp, stops)
    if args.verified:
        routes = apply_verified(routes, args.verified, stamp)
    if not routes:
        raise ValueError("No complete routes in the source exports")
    write_catalog(args.output, stamp, stops, routes)


if __name__ == "__main__":
    main()
