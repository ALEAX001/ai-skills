"""Offline tests. All route and stop records here are synthetic."""

import gzip
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
from uuid import UUID

import update_bindings as bind


def key(n):
    return str(UUID(int=n))


def point(num, code):
    return {"num": num, "id": key(code), "lat": 55 + code / 1000, "lon": 37.00001}


class BindingTests(unittest.TestCase):
    def setUp(self):
        self.catalog = {
            "date": "2027-01-01",
            "stops": [[11, "А", 55.011, 37, 11], [22, "Б", 55.022, 37, 22]],
            "routes": [["90", [11, 22]], ["90", [22, 11]]],
        }
        self.verified = {
            "date": self.catalog["date"],
            "routes": [["90", key(1), key(2), [11, 22]], ["90", key(1), key(3), [22, 11]]],
        }
        self.nodes = [point(2, 22), point(1, 11)]
        self.routes = [{
            "id": key(1), "number": "90", "type": "bus",
            "directions": [
                {"routePaths": [{"id": key(2), "stops": self.nodes}]},
                {"routePaths": [{"id": key(3), "stops": [point(1, 22), point(2, 11)]}]},
            ],
        }]

    def build(self):
        return bind.make_bindings(self.catalog, self.verified, lambda rid: self.routes[0])

    def test_orders_by_num_and_keeps_shared_stops(self):
        self.assertEqual(self.build(), {
            "11": key(11), "22": key(22),
            "paths": [["90", key(2), [11, 22]], ["90", key(3), [22, 11]]],
        })

    def test_ambiguity_even_when_closer(self):
        self.catalog["stops"].append([33, "В", 55.01101, 37, 33])
        with self.assertRaisesRegex(ValueError, "within 2 m"):
            self.build()

    def test_changed_order(self):
        self.nodes[0]["num"], self.nodes[1]["num"] = 1, 2
        with self.assertRaisesRegex(ValueError, "Wrong order"):
            self.build()

    def test_conflicting_uuid(self):
        self.nodes[0]["id"] = key(99)
        with self.assertRaisesRegex(ValueError, "Conflicting"):
            self.build()

    def test_missing_direction(self):
        self.routes[0]["directions"].pop()
        with self.assertRaisesRegex(ValueError, "direction"):
            self.build()

    def test_invalid_coordinate(self):
        for value in (None, float("nan"), "55.011", True):
            with self.subTest(value=value), self.assertRaises(ValueError):
                self.nodes[1]["lat"] = value
                self.build()

    @patch.object(bind, "fetch_route", side_effect=AssertionError("network not allowed"))
    def test_file_round_trip_and_failure_preserves_previous(self, offline):
        with TemporaryDirectory() as temp:
            folder = Path(temp)
            catalog, verified = folder / "catalog.json.gz", folder / "verified.json"
            routes, output = folder / "routes.json", folder / "bindings.json"
            catalog.write_bytes(gzip.compress(json.dumps(self.catalog).encode()))
            verified.write_text(json.dumps(self.verified), encoding="utf-8")
            routes.write_text(json.dumps(self.routes), encoding="utf-8")
            bind.update(catalog, verified, bind.offline_reader(routes), output)
            prior = output.read_bytes()
            self.assertEqual(json.loads(prior), self.build())
            self.nodes[0]["lon"] = 37.1
            routes.write_text(json.dumps(self.routes), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "within 2 m"):
                bind.update(catalog, verified, bind.offline_reader(routes), output)
            self.assertEqual(output.read_bytes(), prior)
            offline.assert_not_called()


if __name__ == "__main__":
    unittest.main()
