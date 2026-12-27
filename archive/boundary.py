"""Synthetic event time split. No Kafka, S3 or production data."""

import tempfile
from pathlib import Path

import chdb
import pyarrow as pa
from pyiceberg.catalog.sql import SqlCatalog
from pyiceberg.expressions import LessThan, LessThanOrEqual

end = 14 * 86400
cut = end - 7 * 86400
times = list(range(0, end, 60)) + [cut - 1, cut + 1]
rows = pa.table({"event_id": range(len(times)), "event_time": times})
with tempfile.TemporaryDirectory() as temp:
    catalog = SqlCatalog(
        "demo", uri=f"sqlite:///{temp}/catalog.db", warehouse=Path(temp).as_uri()
    )
    catalog.create_namespace("test")
    table = catalog.create_table("test.events", schema=rows.schema)
    table.append(rows)

    def cold(condition):
        return (
            table.scan(row_filter=condition("event_time", cut))
            .to_arrow()["event_id"]
            .to_pylist()
        )

    hot = chdb.query(
        f"SELECT event_id FROM Python(rows) WHERE event_time >= {cut} AND event_time < {end}",
        "ArrowTable",
    )["event_id"].to_pylist()
    overlap = set(hot).intersection(cold(LessThanOrEqual))
    assert overlap == {times.index(cut)}
    past = cold(LessThan)
    assert sorted(hot + past) == list(range(len(times)))
    print(
        "rows",
        len(times),
        "inclusive overlap",
        len(overlap),
        "hot",
        len(hot),
        "cold",
        len(past),
        "missing",
        0,
        "duplicates",
        0,
    )
