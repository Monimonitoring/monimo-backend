"""Dedicated ClickHouse index for the archive. Never writes to the APM tables."""

import os
import time

from pyiceberg.expressions import And, GreaterThanOrEqual, LessThan

from events import events

WEEK = 7 * 86400 * 10**9
COLUMNS = "topic,partition_id,koffset,ordinal,event_ns,service,label"
DDL = """CREATE TABLE IF NOT EXISTS archive_event_index
(topic String, partition_id Int32, koffset Int64, ordinal UInt64,
event_ns Int64, service String, label String)
ENGINE = ReplacingMergeTree
PARTITION BY intDiv(event_ns, 86400000000000)
ORDER BY (event_ns, topic, partition_id, koffset, ordinal)"""


def index_rows(row):
    topic = row["topic"]
    if topic == "raw":
        topic = {
            b"logs": "raw.logs",
            b"metrics": "raw.metrics",
            b"traces": "raw.traces",
        }.get(row["key"])
        if not topic:
            return
    for i, (ns, service, label) in enumerate(events(topic, row["payload"])):
        if 0 < ns < 2**63:
            yield (
                row["topic"],
                row["partition_id"],
                row["koffset"],
                i,
                ns,
                service,
                label,
            )


class Hot:
    def __init__(self):
        import clickhouse_connect

        self.client = clickhouse_connect.get_client(
            dsn=os.environ["ARCHIVE_CLICKHOUSE"]
        )
        self.client.command(DDL)

    def insert(self, rows):
        if rows:
            self.client.insert(
                "archive_event_index", rows, column_names=COLUMNS.split(",")
            )

    def select(self, sql):
        return self.client.query(sql).result_rows


def query(table, hot, start, end, now=None):
    """Return event references, service and signal label for [start, end)."""
    now = time.time_ns() if now is None else now
    if not 0 <= start < end <= now < 2**63:
        raise ValueError("require 0 <= start < end <= now")
    cut = now - WEEK
    result = []
    if start < cut:
        table.refresh()
        upper = min(end, cut)
        scope = And(GreaterThanOrEqual("max_ns", start), LessThan("min_ns", upper))
        for batch in table.scan(row_filter=scope).to_arrow_batch_reader():
            for row in batch.to_pylist():
                result.extend(r for r in index_rows(row) if start <= r[4] < upper)
    lower = max(start, cut)
    if lower < end:
        result.extend(
            hot.select(
                f"SELECT {COLUMNS} FROM archive_event_index FINAL "
                f"WHERE event_ns >= {int(lower)} AND event_ns < {int(end)}"
            )
        )
    return sorted(result, key=lambda r: (r[4], *r[:4]))
