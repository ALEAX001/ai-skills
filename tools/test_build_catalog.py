"""Run with python -B -m unittest discover -s tools from the project root."""

import gzip
import io
import json
from datetime import date
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from zipfile import ZipFile

import build_catalog as cat


DAY = date(2027, 1, 1)


def stop(num, name, lon, kind="Автобус"):
    return {"stop_id": num, "stop_name": name, "TransportType": kind,
            "geodata_center": {"type": "Point", "coordinates": [lon, 55.8]}}


def zipped(path, contents):
    with ZipFile(path, "w") as archive:
        archive.writestr("data-60662-23-12-2026.json", json.dumps(contents).encode("utf-8-sig"))


def legs(trip, *ids):
    return [(trip, sid, i) for i, sid in enumerate(ids, 1) if sid is not None]


class CatalogTests(unittest.TestCase):
    def test_fragmented_json(self):
        class ShortRead(io.StringIO):
            def read(self, size=-1):
                return super().read(3)

        data = [{"a": 321, "b": 'text "}, {"'}, {"a": 5}]
        self.assertEqual(list(cat.json_array(ShortRead(json.dumps(data)))), data)
        with self.assertRaises(ValueError):
            list(cat.json_array(io.StringIO('[{"a": 1}')))

    def test_groups_keep_distinct_platforms(self):
        with TemporaryDirectory() as temp:
            path = Path(temp) / "60662JSON.zip"
            sample = [stop(3, "Ул. Клары Цеткин", 37.5),
                      stop(2, "Улица Клары Цеткин", 37.501, ["Автобус", "Трамвай"]),
                      stop(5, "Улица Клары Цеткин", 37.8), stop(1, "Депо", 37.5, "Трамвай")]
            zipped(path, sample)
            self.assertEqual(cat.export_date(path).isoformat(), "2026-12-23")
            stops = cat.prepare_stops(path)
            self.assertEqual(list(stops), [2, 3, 5])
            self.assertEqual([s[4] for s in stops.values()], [2, 2, 5])
            zipped(path, sample[::-1])
            self.assertEqual(stops, cat.prepare_stops(path))
            zipped(path, sample + [sample[0]])
            with self.assertRaises(ValueError):
                cat.prepare_stops(path)

    def test_csv_schedule(self):
        with TemporaryDirectory() as temp:
            f = Path(temp) / "60661CSV.zip"
            with ZipFile(f, "w") as archive:
                archive.writestr("times.csv", '"global_id";"Trip code";"Stop code";"Number stop";\n'
                                               '"global_id";"Рейс";"Код";"Номер";\n'
                                               '"1";"42_12_8_101";"5";"4";\n')
            self.assertEqual(list(cat.schedule_rows(f)), [("42_12_8_101", 5, 4)])

    def test_current_calendar_and_prefix_contract(self):
        weekdays = dict.fromkeys("monday tuesday wednesday thursday friday saturday sunday".split(), 0)
        current = dict(weekdays, monday=1, start_date="20200101", end_date="20270101", service_id="9")
        old = dict(current, service_id="8", end_date="20261231")
        empty = dict(current, service_id="7", monday=0)
        self.assertEqual(cat.active_services([current, old, empty], DAY), {"9"})
        with self.assertRaises(ValueError):
            cat.service_keys([dict(route_id="1", service_id="9", trip_id="2_9_0_1")], {"1": "90"}, {"9"})

    def test_no_invented_segments(self):
        rows = (legs("11_3_0_0", 10, 11, 12) + legs("11_3_0_1", None, 11, 12, 13) +
                legs("11_3_1_0", 13, 12, 11, 10) + legs("11_3_1_1", 13, 12, 11, 10) +
                legs("11_3_2_0", 20, None, 22) + legs("11_3_3_0", 30, 31, 32) +
                legs("11_3_3_1", 30, 31, 33) + legs("11_4_0_0", 40, 41) +
                legs("11_3_5_0", 10, 80, 11))
        paths = cat.directed_paths(rows[::-1], {"11_3_1_0": ("11", "3")}, {"3"},
                                   {"11": "90"}, set(range(1, 50)))
        self.assertEqual(paths, {("90", (10, 11, 12, 13)), ("90", (13, 12, 11, 10))})

    def test_atomic_output_keeps_last_valid_snapshot(self):
        with TemporaryDirectory() as temp:
            f = Path(temp) / "catalog.json.gz"
            stops = {i: [i, f"Stop {i}", 55.8, 37.5, i] for i in [1, 2]}
            cat.write_catalog(f, DAY, stops, [("90", [1, 2]), ("90", [1, 2])])
            previous = f.read_bytes()
            self.assertEqual(json.loads(gzip.decompress(previous))["routes"], [["90", [1, 2]]])
            with self.assertRaises(ValueError):
                cat.write_catalog(f, DAY, stops, [("90", [1, 3])])
            self.assertEqual(f.read_bytes(), previous)

    def test_bundled_snapshot(self):
        data = json.loads(gzip.decompress(cat.DEFAULT_OUTPUT.read_bytes()))
        stops = {x[0]: x for x in data["stops"]}
        self.assertEqual(len(data["stops"]), len(stops))
        self.assertTrue(all(x[4] in stops for x in stops.values()))
        paths = [(line, tuple(ids)) for line, ids in data["routes"]]
        self.assertEqual(len(paths), len(set(paths)))
        self.assertTrue(all(len(ids) >= 2 and all(i in stops for i in ids) for _, ids in paths))
        if data["date"] == "2027-01-01":
            self.assertEqual(len(stops), 17165)
            self.assertEqual(len({s[4] for s in stops.values() if s[1] == "Метро «Беломорская»"}), 1)
            self.assertEqual(sorted(len(p) for n, p in paths if n == "90"), [25, 26])
            self.assertFalse(any(stops[i][1] == "Метро «Ховрино»"
                                 for n, p in paths if n == "90" for i in p))
            self.assertTrue(any((10555, 218) in zip(p, p[1:]) for n, p in paths if n == "270"))


if __name__ == "__main__":
    unittest.main()
