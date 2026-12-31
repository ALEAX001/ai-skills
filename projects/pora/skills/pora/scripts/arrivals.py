"""On-demand Moscow departures and a local index of city stop locations."""
import json
from concurrent.futures import ThreadPoolExecutor
from http.client import HTTPException
from urllib.parse import urlencode
import math
import os
import re
import sys
import tempfile
import time
from datetime import datetime, timedelta, timezone
from email.utils import parsedate_to_datetime
from pathlib import Path
from uuid import UUID
from urllib.request import build_opener, HTTPRedirectHandler, Request

MSK = timezone(timedelta(hours=3))
API = "https://moscowtransport.app/api/stop_v2/"
MAX_ARRIVALS = 3
PROFILE = Path(__file__).resolve().parents[1] / "references" / "default-trip.json"
MAX_RECENT = 5
MAX_STOPS = 100
ROUTE_LETTERS = str.maketrans("mceht", "мсент")
SOURCE_RANK = {"forecast": 0, "schedule": 1, "unknown": 2}


class DirectOnly(HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


def number(value, limit, required=True):
    if value is None and not required:
        return None
    if type(value) not in (int, float) or not 0 <= value <= limit:
        raise ValueError("Invalid time or duration")
    return value


def get_json(url, *, fresh=True):
    req = Request(url, headers={"Accept": "application/json", "Cache-Control": "no-cache"})
    with build_opener(DirectOnly()).open(req, timeout=10) as response:
        if fresh and int(response.headers.get("Age") or 0) != 0:
            raise ValueError("Cached result")
        data = json.loads(response.read(2_000_000))
        received = time.time()
        if fresh and response.headers.get("Date"):
            sent = parsedate_to_datetime(response.headers["Date"])
            if sent.tzinfo is None or abs(received - sent.timestamp()) > 60:
                raise ValueError("Stale response date")
        return data, received


def fetch(uid):
    return get_json(API + uid)


def route_info(value):
    """Only for setup. Return exact bus matches or the ordered stops of one route."""
    base = "https://api.moscowapp.mos.ru/v8.2/"
    if re.fullmatch(r"[а-яa-z0-9-]{1,12}", line_key(value)):
        url = base + "suggest?" + urlencode({"query": line_key(value), "types": "Route"})
        result, _ = get_json(url, fresh=False)
        return [{"id": r["id"], "name": r.get("description")} for r in result["data"]
                if r.get("name") == "Автобус" and line_key(r["route"]["number"]) == line_key(value)]
    uid = stop_key({"id": value})
    route, _ = get_json(base + "route_v3/" + uid, fresh=False)
    if route["id"] != uid or route["type"] != "bus":
        raise ValueError("Unexpected route")
    result = {"number": route["number"], "paths": [
        {"to": path["endStopName"], "stops": [[s["name"], s["id"]]
         for s in sorted(path["stops"], key=lambda s: s["num"])]}
        for direction in route["directions"] for path in direction["routePaths"]]}
    remember_stops(s for d in route["directions"] for p in d["routePaths"] for s in p["stops"])
    return result


def clock(instant):
    return datetime.fromtimestamp(instant, MSK).isoformat(timespec="seconds")


def line_key(value):
    """Match common typing variants, preserving the displayed route number."""
    return "".join(str(value).lower().split()).translate(ROUTE_LETTERS)


def route_filter(routes):
    if routes is None:
        return None
    if not isinstance(routes, list):
        raise ValueError("routes must be a list")
    return {line_key(route) for route in routes}


def stop_key(cfg):
    uid = cfg["id"]
    if not isinstance(uid, str) or not re.fullmatch(
            r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}", uid) or UUID(uid).int == 0:
        raise ValueError("Expected a nonzero city stop UUID")
    return uid.lower()


def source_url(uid):
    return API + uid


def cache_file():
    # Use the current OS user's private cache, never a project or plugin directory.
    home = Path.home()
    base = home / "AppData" / "Local" if os.name == "nt" else home / ".cache"
    return base / "pora" / "recent-v1.json"


def plain_label(value, *, location=False):
    check = value.replace("/", "-") if location and isinstance(value, str) else value
    if not isinstance(check, str) or not re.fullmatch(r'[\w .,"«»()№·—–-]{1,96}', check):
        raise ValueError("Invalid stop name or destination")
    if not value.strip() or re.search(r"\d{1,3}[.,]\d{4,}", value):
        raise ValueError("Invalid label")
    return " ".join(value.split())


def normalized_name(label):
    # City data quotes metro names, while confirmed platform labels often omit quotes.
    return " ".join(label.casefold().translate(str.maketrans("", "", '«»"“”„')).split())


def trip_key(record):
    # Codes are mandatory if present on the saved platform. Never fuzzy match.
    return tuple(normalized_name(plain_label(record[k])) for k in ("name", "destination"))


def cache_record(record):
    routes = record["routes"]
    if not isinstance(routes, list) or not 1 <= len(routes) <= 64:
        raise ValueError("Confirm allowed routes first")
    routes = list(dict.fromkeys(line_key(s) for s in routes))
    if not all(re.fullmatch(r"[а-яa-z0-9-]{1,12}", s) for s in routes):
        raise ValueError("Invalid route number")
    return {"id": stop_key({"id": record["id"]}), "name": plain_label(record["name"]),
            "destination": plain_label(record["destination"]), "routes": routes}


def read_cache():
    return read_items(cache_file(), MAX_RECENT, cache_record, 65536)


def read_items(path, limit, validate, max_bytes):
    try:
        if path.is_symlink() or path.parent.is_symlink() or path.stat().st_size > max_bytes:
            return []
        items = json.loads(path.read_text(encoding="utf-8"))
        if not isinstance(items, list) or len(items) > limit:
            return []
        return [validate(item) for item in items]
    except (OSError, RuntimeError, TypeError, KeyError, ValueError, AttributeError):
        return []


def write_cache(items):
    return write_items(cache_file(), items[:MAX_RECENT])


def write_items(path, items):
    temp = None
    try:
        if path.is_symlink() or path.parent.is_symlink():
            return False
        if not items:
            path.unlink(missing_ok=True)
            return True
        path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
        if os.name != "nt" and path.parent.stat().st_mode & 0o077:
            return False
        with tempfile.NamedTemporaryFile("w", dir=path.parent, encoding="utf-8",
                                         delete=False) as handle:
            temp = Path(handle.name)
            json.dump(items, handle, ensure_ascii=False)
        os.replace(temp, path)
        return True
    except (OSError, RuntimeError, ValueError):
        return False
    finally:
        if temp is not None:
            try:
                temp.unlink(missing_ok=True)
            except OSError:
                pass


def stop_file():
    # Keep city locations in the local user's cache, outside the installed plugin.
    base = Path.home() / "AppData/Local/Temp/pora" if os.name == "nt" else cache_file().parent
    return base / "stops-v1.json"


def point(lat, lon):
    if not (type(lat) in (float, int) and type(lon) in (float, int)
            and -90 <= lat <= 90 and -180 <= lon <= 180 and (lat or lon)):
        raise ValueError("Invalid coordinates")
    return lat, lon


def stop_record(raw):
    # Only public fields from the city feed. Never persist a query or a forecast.
    lat, lon = point(raw["lat"], raw["lon"])
    item = {"id": stop_key(raw), "name": plain_label(raw["name"], location=True),
            "lat": lat, "lon": lon}
    if raw.get("address"):
        try:
            item["address"] = plain_label(raw["address"], location=True)
        except ValueError:
            pass
    return item


def read_stops():
    return read_items(stop_file(), MAX_STOPS, stop_record, 131072)


def remember_stops(records):
    fresh = {}
    for raw in records:
        try:
            item = stop_record(raw)
        except (TypeError, ValueError, KeyError, AttributeError):
            continue
        fresh[item["id"]] = item
    if not fresh:
        return
    old = read_stops()
    for item in old:
        current = fresh.setdefault(item["id"], item)
        if "address" in item and (current["lat"], current["lon"]) == (item["lat"], item["lon"]):
            current.setdefault("address", item["address"])
    items = list(fresh.values())[:MAX_STOPS]
    if items != old:
        write_items(stop_file(), items)


def place_words(text):
    text = normalized_name(text).replace("\u0451", "е")
    text = re.sub(r"^(?:до|к|от|на|у|из|с)\s+", "", text)
    text = re.sub(r"^(?:станци[яию]\s+метро|м\.)\s*", "метро ", text)
    text = re.sub(r"\b(?:д|дом)\.?\s*(?=\d)", "", text)
    text = re.sub(r"\bул\.?(?=\W|$)|\bулиц[аыеу]\b", "улица", text)
    text = re.sub(r"([сц]к|н|в)(?:ой|ую)\b", r"\1ая", text)
    return set(re.findall(r"\w+(?:/\d+)?", text)) - {"г", "москва"}


def find_stops(value):
    items = read_stops()
    if isinstance(value, str) and 0 < len(value) <= 160:
        words = place_words(value)
        return [s for s in items if words and any(
            words <= place_words(label) for label in (s["name"], s.get("address", "")))]
    if isinstance(value, list) and len(value) == 2:
        lat, lon = point(*value)
        for s in items:
            dx = (s["lon"] - lon) * math.cos(math.radians(lat))
            s["distance_m"] = round(111195 * math.hypot(s["lat"] - lat, dx))
        return sorted(items, key=lambda s: s["distance_m"])[:5]
    raise ValueError("Expected stop name, address or [lat, lon]")


def metadata(status, **extra):
    return dict(status=status, lines=[], buses=[], problems=[], sources={}, **extra)


def effective_routes(stop, shared):
    local = route_filter(stop.get("routes"))
    if local is None:
        return shared
    return local if shared is None else local & shared


def default_request(query):
    """Use only the packaged trip. Observations must come from this invocation."""
    try:
        trip = json.loads(PROFILE.read_text(encoding="utf-8-sig")).get("default_trip")
    except FileNotFoundError:
        trip = None
    if not trip or not trip.get("stops"):
        return metadata("needs_setup")
    if set(query) - {"here", "delay", "reachable_only", "observations", "links_only", "remember"}:
        raise ValueError("Provide explicit stops for a different trip")
    stops = trip["stops"]
    if not isinstance(stops, list) or not 1 <= len(stops) <= 6:
        raise ValueError("Invalid default stops")
    options = dict(query, stops=[], routes=trip.get("routes"), buffer=trip.get("buffer"),
                   destination=trip.get("destination"))
    for saved in stops:
        stop = {k: saved[k] for k in ("id", "name", "walk", "routes") if k in saved}
        try:
            stop_key(stop)
        except (KeyError, ValueError, TypeError):
            return metadata("needs_uuid")
        options["stops"].append(stop)
    return options


def read_stop(cfg, shared_routes=None):
    uid = stop_key(cfg)
    walk = number(cfg.get("walk"), 1440, False)
    allowed = effective_routes(cfg, shared_routes)
    if "data" in cfg:
        raw = cfg["data"]
        when = number(cfg["received"], 10**11)
    else:
        raw, when = fetch(uid)
    if (raw.get("id") != uid or not isinstance(raw.get("routePath"), list)
            or not isinstance(raw.get("name"), str) or not raw["name"].strip()):
        raise ValueError("Unexpected stop or format")
    if cfg.get("name"):
        expected = normalized_name(cfg["name"])
        actual = normalized_name(raw["name"])
        if actual not in (expected, re.sub(r"\s*·\s*\d+[a-zа-я]$", "", expected)):
            raise ValueError("Stop name mismatch")
    rows = []
    for path in raw["routePath"]:
        if not isinstance(path, dict) or path.get("type") != "bus":
            continue
        route = str(path.get("number") or "").strip()
        if not route or (allowed is not None and line_key(route) not in allowed):
            continue
        for item in path.get("externalForecast") or []:
            if not isinstance(item, dict):
                continue
            try:
                seconds = number(item.get("time"), 86400)
            except ValueError:
                continue
            flag = item.get("byTelemetry")
            kind = {1: "forecast", 0: "schedule"}.get(flag, "unknown") if type(flag) is int else "unknown"
            trip = item.get("tmId")
            key = None
            if type(trip) is int and trip > 0 and item.get("routePathId"):
                key = (route, str(item["routePathId"]), trip)
            rows.append((uid, route, path.get("lastStopName"), when + seconds, walk, kind, key))
    return raw.get("name"), when, rows, raw if "data" not in cfg else None


def stop_labels(names):
    """Distinguish same-name platforms without changing route matching or ETA order."""
    groups = {}
    for uid, name in names.items():
        if not isinstance(name, str) or not name.strip():
            continue
        key = normalized_name(name).replace("\u0451", "е")
        key, _, platform = key.partition("·")
        key = key.strip()
        code = re.fullmatch(r"(\d+)([a-zа-я]?)", platform.strip())
        key = re.sub(r"(?<!\w)ул\.?(?=\s|,|$)", "улица", key)
        key = re.sub(r"(?<!\w)пл\.?(?=\s|,|$)", "площадь", key)
        # Prefer posted bay numbers when present. City IDs resolve ties.
        sort_key = (int(code[1]), code[2]) if code else (math.inf, "")
        groups.setdefault(key, []).append((*sort_key, -UUID(uid).int, uid))
    # Number distinct city IDs before filtering. The labels are local to this
    # set of platforms, not official stop numbers or a ranking of departures.
    labels = {}
    for key in sorted(groups):
        if len(groups[key]) > 1:
            for _, _, _, uid in sorted(groups[key]):
                labels[uid] = f"Остановка {len(labels) + 1}"
    return labels


def display_line(row):
    suffix = {"forecast": "", "schedule": " (по расписанию)", "unknown": " (время примерное)"}
    arrival = "прибывает" if row.get("arriving") else row["arrival"][11:16]
    label = " · " + row["stop_label"] if row.get("stop_label") else ""
    return f"{row['bus']} — {arrival}{suffix[row['source']]}{label}"


def compact(rows):
    """Keep distinct departures, resolving duplicate observations before limiting."""
    events = {}
    for row in rows:
        signature = (row["id"], line_key(row["bus"]), row["towards"],
                     row["arrival"], row["_trip"])
        if signature not in events or SOURCE_RANK[row["source"]] < SOURCE_RANK[events[signature]["source"]]:
            events[signature] = row
    pairs = {}
    for row in events.values():
        trip = row.pop("_trip")
        if trip and row["towards"]:
            pairs.setdefault((trip, row["towards"]), []).append(row)
    for index, pair in enumerate(pairs.values(), 1):
        if len(pair) != 2 or pair[0]["id"] == pair[1]["id"]:
            continue
        first, second = pair
        if not 0 <= second["_eta"] - first["_eta"] <= 240:
            continue
        # A known reachable ride beats an uncertain one. A later departure
        # deadline gives more margin. On a tie, prefer the shorter walk.
        def rank(row):
            return ({True: 2, None: 1, False: 0}[row["fits"]], row["leave_by"] or "",
                    -(row["_walk"] if row["_walk"] is not None else math.inf))
        keep, drop = sorted((first, second), key=rank, reverse=True)
        keep["possible_same_trip"] = index
        drop["_skip"] = True
    selected = sorted((row for row in events.values() if not row.get("_skip")),
                      key=lambda row: (row["_eta"], SOURCE_RANK[row["source"]]))[:MAX_ARRIVALS]
    return [{k: v for k, v in row.items() if not k.startswith("_")} for row in selected]


def arrivals(query, now=None):
    """Input times are Unix seconds. Walking, buffer and delay are minutes."""
    if "find_stop" in query or "stop_cache" in query:
        if len(query) != 1:
            raise ValueError("Query stop locations separately")
        if "find_stop" in query:
            matches = find_stops(query["find_stop"])
            return {"status": "matches" if matches else "cache_miss", "stops": matches}
        if query["stop_cache"] == "list":
            return {"status": "locations", "stops": read_stops()}
        if query["stop_cache"] == "clear":
            return {"status": "cleared" if write_items(stop_file(), []) else "cache_unavailable"}
        raise ValueError("Use list or clear")
    if "cache" in query:
        if query["cache"] == "list":
            return metadata("recent", recent=read_cache())
        if query["cache"] == "clear":
            return metadata("cleared" if write_cache([]) else "cache_unavailable")
        raise ValueError("Use list or clear")
    matched = None
    if "recent" in query:
        selector = query["recent"]
        if "stops" in query or not isinstance(selector, dict) or set(selector) != {"name", "destination"}:
            return metadata("cache_miss")
        try:
            lookup = trip_key(selector)
        except ValueError:
            return metadata("cache_miss")
        matches = [item for item in read_cache() if trip_key(item) == lookup]
        if len(matches) != 1:
            return metadata("cache_miss")
        matched = matches[0]
        if "destination" in query and query["destination"] != matched["destination"]:
            return metadata("cache_miss")
        query = dict(query, stops=[matched], destination=matched["destination"])
    if "stops" not in query:
        query = default_request(query)
        if "status" in query:
            return query
    stops = query["stops"]
    if not isinstance(stops, list) or not 1 <= len(stops) <= 6:
        raise ValueError("Select 1 to 6 stops")
    buffer = number(query.get("buffer"), 1440, False)
    delay = number(query.get("delay", 0), 1440)
    routes = route_filter(query.get("routes"))
    if query.get("links_only") is True or "observations" in query:
        requirements = []
        for stop in stops:
            uid = stop_key(stop)
            allowed = effective_routes(stop, routes)
            requirements.append({"id": uid, "name": stop.get("name"), "url": source_url(uid),
                                 "routes": sorted(allowed) if allowed is not None else None})
        labels = stop_labels({s["id"]: s["name"] for s in requirements})
        for item in requirements:
            if item["id"] in labels:
                item["stop_label"] = labels[item["id"]]
        observed = query.get("observations", {})
        ids = {item["id"] for item in requirements}
        if not isinstance(observed, dict) or set(observed) - ids:
            raise ValueError("Unknown observation")
        missing = [item for item in requirements if item["id"] not in observed]
        if query.get("links_only") is True or missing:
            return metadata("needs_data", destination=query.get("destination"),
                            required_data=requirements if query.get("links_only") is True else missing)
        if any(not isinstance(item, dict) or set(item) != {"received", "data"}
               for item in observed.values()):
            raise ValueError("Expected received and data")
        stops = [dict(stop, **observed[stop_key(stop)]) for stop in stops]
    reachable_only = query.get("reachable_only") is True
    here = query.get("here") is True
    if here and len(stops) != 1:
        raise ValueError("Choose the current platform")
    if here:
        buffer = 0
    received, problems, confirmed = {}, [], {}
    network_error = False
    errors = (OSError, HTTPException, ValueError, KeyError, TypeError, AttributeError, OverflowError)
    for stop in stops:
        try:
            uid = stop_key(stop)
            if uid in confirmed:
                if confirmed[uid] == stop:
                    continue
                raise ValueError("Conflicting stop filters")
            confirmed[uid] = stop
        except errors as err:
            problems.append({"stop": stop.get("id") if isinstance(stop, dict) else None,
                             "error": type(err).__name__})

    def load_one(stop):
        try:
            return read_stop(stop, routes)
        except errors as err:
            return err

    # At most six unique platforms. Preserve input order for equal arrivals.
    if sum("data" not in stop for stop in confirmed.values()) > 1:
        with ThreadPoolExecutor(max_workers=len(confirmed)) as pool:
            results = list(pool.map(load_one, confirmed.values()))
    else:
        results = map(load_one, confirmed.values())
    for uid, result in zip(confirmed, results):
        if isinstance(result, Exception):
            network_error |= isinstance(result, (OSError, HTTPException))
            problems.append({"stop": uid, "error": type(result).__name__})
        else:
            received[uid] = result
    at = time.time() if now is None else now
    result = {"as_of": clock(at), "sources": {}, "problems": problems, "buses": []}
    candidates = []
    too_early = 0
    locations = []
    for uid, (name, stamp, rows, raw) in received.items():
        if not 0 <= at - stamp <= 60:
            problems.append({"stop": uid, "error": "Check freshness"})
            continue
        if raw is not None:
            locations.append(raw)
        result["sources"][uid] = {"name": name, "read_at": clock(stamp)}
        if confirmed[uid].get("name"):
            result["sources"][uid]["platform"] = confirmed[uid]["name"]
        result["sources"][uid]["url"] = source_url(uid)
        for _, line, dest, eta, walk, kind, key in rows:
            arriving = eta == stamp and at - stamp <= 15
            if eta < at and not arriving:
                continue
            if here:
                walk = 0
            leave = None if walk is None or buffer is None else eta - 60 * (walk + buffer)
            row = {"id": uid, "bus": line, "towards": dest if isinstance(dest, str) else None,
                   "source": kind, "_eta": eta, "_walk": walk, "_trip": key,
                   "arrival": clock(eta), "seconds_left": max(0, math.floor(eta - at)),
                   "leave_by": None if leave is None or here else clock(leave),
                   "fits": None if leave is None else leave >= at + delay * 60}
            if arriving:
                row.update(arriving=True, leave_by=None)
                if here:
                    row["fits"] = delay == 0
            if reachable_only and row["fits"] is False:
                too_early += 1
            else:
                candidates.append(row)
    remember_stops(locations)
    if network_error and not result["sources"]:
        result["status"] = "api_unavailable"
    result["buses"] = compact(candidates)
    # Keep labels on partial results even if one of the requested boards failed.
    names = {uid: cfg.get("name") or result["sources"].get(uid, {}).get("name")
             for uid, cfg in confirmed.items()}
    labels = stop_labels(names)
    for uid, source in result["sources"].items():
        if uid in labels:
            source["stop_label"] = labels[uid]
    for row in result["buses"]:
        if row["id"] in labels:
            row["stop_label"] = labels[row["id"]]
    result["lines"] = [display_line(row) for row in result["buses"]]
    result["all_too_early"] = too_early > 0 and not candidates
    if query.get("remember") is True or matched is not None:
        entries = read_cache()
        changes = 0
        for uid in result["sources"]:
            stop = confirmed[uid]
            try:
                # Never save the input payload, walking time, or arrival data.
                item = matched or cache_record({
                    "id": uid, "name": stop.get("name") or received[uid][0],
                    "routes": sorted(effective_routes(stop, routes) or []),
                    "destination": query.get("destination")})
            except (TypeError, KeyError, ValueError, AttributeError):
                continue
            entries = [item] + [e for e in entries if trip_key(e) != trip_key(item)]
            changes += 1
        result["cache_saved"] = bool(changes) and write_cache(entries)
    return result


def reply(result):
    if result.get("status") in ("needs_setup", "needs_uuid"):
        return "Откуда и куда едем?"
    if result.get("status") == "api_unavailable":
        return "Сейчас не могу узнать, когда придет автобус."
    if result["problems"] and not result["sources"]:
        return "Сейчас не могу узнать, когда придет автобус."
    lines = result["lines"] or ["Пока не видно, когда придет следующий автобус."]
    if result["problems"] and result["sources"]:
        checked = [s.get("stop_label") or s.get("platform") or s["name"]
                   for s in result["sources"].values()]
        if len(checked) == 1 and checked[0].startswith("Остановка "):
            lines = lines + ["Проверена только " + checked[0].lower() + "."]
        else:
            lines = lines + ["Проверены только " + ", ".join(checked) + "."]
    return "\n".join(lines)


if __name__ == "__main__":
    sys.stdin.reconfigure(encoding="utf-8-sig")
    sys.stdout.reconfigure(encoding="utf-8")
    args = sys.argv[1:]
    try:
        if args == ["--now"] or (not args and sys.stdin.isatty()):
            print(reply(arrivals({})))
        elif len(args) == 2 and args[0] == "--route":
            print(json.dumps(route_info(args[1]), ensure_ascii=False))
        elif not args:
            print(json.dumps(arrivals(json.load(sys.stdin)), ensure_ascii=False))
        else:
            sys.exit("python arrivals.py --now | --route NUMBER | --route UUID")
    except (OSError, HTTPException):
        print("Сейчас не могу узнать, когда придет автобус.")
    except (ValueError, KeyError, TypeError, AttributeError) as exc:
        sys.exit("Уточни, пожалуйста, остановку и направление.")
