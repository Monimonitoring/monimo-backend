import json
import os
import tempfile
import time
import unittest
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from threading import Barrier

from chdb import session

from archive import open_table, persist, writer
from events import REQUESTS, events
from tier import DDL, WEEK, query


class Message:
    def __init__(self, offset, payload, topic="raw", key=b"logs"):
        self.pos, self.data, self.name, self.signal = offset, payload, topic, key

    def offset(self):
        return self.pos

    def value(self):
        return self.data

    def topic(self):
        return self.name

    def key(self):
        return self.signal

    def headers(self):
        return []

    def partition(self):
        return 0

    def error(self):
        return None

    def timestamp(self):
        return 1, time.time_ns() // 1000000


def logs(*times):
    req = REQUESTS["raw.logs"]()
    records = req.resource_logs.add().scope_logs.add().log_records
    for t in times:
        records.add(time_unix_nano=t, severity_text="INFO")
    return req.SerializeToString()


class LocalHot:
    def __init__(self):
        self.db = session.Session()
        self.db.query(DDL)

    def insert(self, rows):
        if rows:
            # Generated test rows only
            self.db.query(
                "INSERT INTO archive_event_index VALUES " + ",".join(map(str, rows))
            )

    def select(self, sql):
        return [
            tuple(row)
            for row in json.loads(
                self.db.query(
                    sql + " SETTINGS output_format_json_quote_64bit_integers=0",
                    "JSONCompact",
                ).bytes()
            )["data"]
        ]


class Integration(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.db = self.root / "catalog.db"
        self.table = open_table(self.db, self.root.as_uri())

    def test_boundary_late_replay(self):
        hot = LocalHot()
        self.addCleanup(hot.db.close)
        now = time.time_ns()
        cut = now - WEEK
        batch = [Message(0, logs(cut - 1, cut, cut + 1))]
        # Crash between archive and hot index.
        persist(self.table, batch, now=now)
        for _ in range(2):
            self.assertEqual(persist(self.table, batch, hot, now)[1], 0)

        def read(clock):
            return [int(r[4]) for r in query(self.table, hot, cut - 10, now, clock)]

        self.assertEqual(read(now), [cut - 1, cut, cut + 1])
        persist(self.table, [Message(1, logs(cut - 3), "raw.logs", None)], hot, now)
        self.assertEqual(read(now), [cut - 3, cut - 1, cut, cut + 1])
        self.assertEqual(read(now + 10), read(now))
        self.assertEqual(self.table.scan().to_arrow().num_rows, 2)

    def test_fixtures(self):
        folder = Path(os.getenv("FIXTURES", "../common/src/test/resources/fixtures"))
        for topic in REQUESTS:
            data = (folder / (topic[4:] + ".pb")).read_bytes()
            decoded = list(events(topic, data))
            self.assertTrue(decoded)
            self.assertTrue(all(r[0] for r in decoded))
            print(topic, len(decoded))

    def test_concurrent_replay(self):
        db = os.getenv("TEST_PG", self.db)
        with writer(db):
            table = open_table(db, self.root.as_uri())
        gate = Barrier(2)

        def write(i):
            with writer(db):
                current = open_table(db, self.root.as_uri())
            gate.wait(timeout=20)
            with writer(db):
                return persist(
                    current, [Message(j, logs(123)) for j in range(i, i + 100)]
                )[1]

        with ThreadPoolExecutor(2) as pool:
            counts = list(pool.map(write, [0, 50]))
        table.refresh()
        self.assertEqual(sum(counts), 150)
        self.assertEqual(
            sorted(table.scan().to_arrow()["koffset"].to_pylist()), list(range(150))
        )
        print("overlap", counts)


if __name__ == "__main__":
    unittest.main()
