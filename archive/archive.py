"""Use a dedicated catalog per Kafka cluster and topic generation."""

import os
import time
from contextlib import contextmanager
from itertools import groupby

import pyarrow as pa
from confluent_kafka import Consumer, TopicPartition
from google.protobuf.message import DecodeError
from pyiceberg.catalog.sql import SqlCatalog
from pyiceberg.expressions import And, EqualTo, GreaterThanOrEqual, LessThanOrEqual

from tier import WEEK, Hot, index_rows, query

TOPICS = ["raw.logs", "raw.traces", "raw.metrics"]
SCHEMA = pa.schema(
    [
        ("topic", pa.string()),
        ("partition_id", pa.int32()),
        ("koffset", pa.int64()),
        ("kafka_ms", pa.int64()),
        ("key", pa.binary()),
        (
            "headers",
            pa.list_(pa.struct([("name", pa.string()), ("value", pa.binary())])),
        ),
        ("payload", pa.binary()),
        ("min_ns", pa.int64()),
        ("max_ns", pa.int64()),
        ("parse_status", pa.string()),
    ]
)


def open_table(db, warehouse, **options):
    catalog = SqlCatalog(
        "monimo",
        uri=str(db)
        if str(db).startswith("postgresql+psycopg://")
        else "sqlite:///" + str(db),
        warehouse=warehouse,
        **options,
    )
    catalog.create_namespace_if_not_exists("archive")
    return catalog.create_table_if_not_exists("archive.raw_v2", schema=SCHEMA)


def consumer(brokers):
    return Consumer(
        {
            "bootstrap.servers": brokers,
            "group.id": "monimo-iceberg-v2",
            "enable.auto.commit": False,
            "enable.auto.offset.store": False,
            "allow.auto.create.topics": False,
            "auto.offset.reset": "earliest",
            "isolation.level": "read_committed",
        }
    )


def persist(table, messages, hot=None, now=None):
    now = time.time_ns() if now is None else now
    recent = []
    for m in messages:
        if m.error() or m.topic() not in [*TOPICS, "raw"]:
            raise RuntimeError(m.error() or m.topic())
    table.refresh()
    rows, checkpoints = [], []
    key = lambda m: (m.topic(), m.partition(), m.offset())
    for (topic, part), items in groupby(
        sorted(messages, key=key), lambda m: key(m)[:2]
    ):
        batch = list(items)
        lo, hi = batch[0].offset(), batch[-1].offset()
        scope = And(
            EqualTo("topic", topic),
            EqualTo("partition_id", part),
            GreaterThanOrEqual("koffset", lo),
            LessThanOrEqual("koffset", hi),
        )
        known = set(
            table.scan(row_filter=scope, selected_fields=("koffset",))
            .to_arrow()["koffset"]
            .to_pylist()
        )
        for m in batch:
            headers = [
                {"name": name, "value": value} for name, value in m.headers() or []
            ]
            row = {
                "topic": topic,
                "partition_id": part,
                "koffset": m.offset(),
                "kafka_ms": m.timestamp()[1],
                "key": m.key(),
                "headers": headers,
                "payload": m.value(),
            }
            try:
                records = list(index_rows(row))
                status = "ok" if records else "no_timed_events"
            except (DecodeError, TypeError):
                records, status = [], "invalid"
            # Repair a failed ClickHouse write even if Iceberg already committed.
            recent.extend(r for r in records if r[4] >= now - WEEK - 3600 * 10**9)
            if m.offset() not in known:
                known.add(m.offset())
                times = [r[4] for r in records]
                row.update(
                    min_ns=min(times, default=None),
                    max_ns=max(times, default=None),
                    parse_status=status,
                )
                rows.append(row)
        checkpoints.append(TopicPartition(topic, part, hi + 1))
    if rows:
        table.append(pa.Table.from_pylist(rows, schema=SCHEMA))
    if hot is not None:
        hot.insert(recent)
    return checkpoints, len(rows)


@contextmanager
def writer(db):
    # Serialize read/check/append even when two consumers overlap on rebalance.
    if str(db).startswith("postgresql+psycopg://"):
        import psycopg

        with psycopg.connect(
            db.replace("postgresql+psycopg:", "postgresql:", 1)
        ) as conn:
            conn.execute("SELECT pg_advisory_xact_lock(782463920)")
            yield
    else:
        import fcntl

        with open(str(db) + ".lock", "a") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            yield


def flush(c, table, batch, hot=None, db=None):
    if db is None:
        db = os.environ["ARCHIVE_CATALOG"]
    with writer(db):
        offsets, written = persist(table, batch, hot)
    for result in c.commit(offsets=offsets, asynchronous=False):
        if result.error:
            raise RuntimeError(result.error)
    return written


if __name__ == "__main__":
    import json
    import sys

    db = os.environ["ARCHIVE_CATALOG"]
    opts = (
        {"s3.endpoint": os.environ["ARCHIVE_ENDPOINT"]}
        if os.getenv("ARCHIVE_ENDPOINT")
        else {}
    )
    with writer(db):
        table = open_table(db, os.environ["ARCHIVE_WAREHOUSE"], **opts)
    hot = Hot()
    if len(sys.argv) > 1:
        if len(sys.argv) != 4 or sys.argv[1] != "query":
            sys.exit("query START_NS END_NS")
        for event in query(table, hot, int(sys.argv[2]), int(sys.argv[3])):
            print(json.dumps(event, ensure_ascii=False))
        sys.exit()
    topics = {"single": ["raw"], "split": TOPICS}[os.getenv("ARCHIVE_LAYOUT", "single")]
    client = consumer(os.environ["ARCHIVE_BROKERS"])
    try:
        client.subscribe(topics)
        while True:
            batch = client.consume(2500, timeout=2)
            if batch:
                print(
                    "received",
                    len(batch),
                    "appended",
                    flush(client, table, batch, hot, db),
                    flush=True,
                )
    finally:
        client.close()
