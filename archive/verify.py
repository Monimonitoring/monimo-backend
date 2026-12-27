import logging
import os
import tempfile
from pathlib import Path

import boto3
from confluent_kafka import Producer, TopicPartition
from moto.server import ThreadedMotoServer

from archive import TOPICS, consumer, flush, open_table, persist

logging.getLogger("werkzeug").setLevel(logging.ERROR)
os.environ.update(
    AWS_ACCESS_KEY_ID="test",
    AWS_SECRET_ACCESS_KEY="test",
    AWS_DEFAULT_REGION="us-east-1",
    AWS_EC2_METADATA_DISABLED="true",
)
server = ThreadedMotoServer(ip_address="127.0.0.1", port=0, verbose=False)
server.start()
try:
    endpoint = "http://127.0.0.1:" + str(server.get_host_and_port()[1])
    s3 = boto3.client("s3", endpoint_url=endpoint)
    s3.create_bucket(Bucket="monimo-test")
    producer = Producer({"test.mock.num.brokers": 1, "log_level": 0})
    broker = next(iter(producer.list_topics(timeout=5).brokers.values()))
    address = f"{broker.host}:{broker.port}"
    expected = {}
    for topic in TOPICS:
        for i in range(100):
            value = bytes([0, 255, i])
            expected[topic, i] = value
            producer.produce(
                topic,
                partition=0,
                key=topic[4:],
                value=value,
                headers=[("test", b"one"), ("test", b"two")],
            )
    assert producer.flush(8) == 0

    def reader():
        c = consumer(address)
        c.assign([TopicPartition(t, 0, 0) for t in TOPICS])
        return c

    with tempfile.TemporaryDirectory() as temp:

        def table():
            return open_table(
                Path(temp) / "catalog.db",
                "s3://monimo-test/data",
                **{
                    "s3.endpoint": endpoint,
                    "s3.access-key-id": "test",
                    "s3.secret-access-key": "test",
                    "s3.region": "us-east-1",
                },
            )

        c = reader()
        first = c.consume(300, timeout=8)
        assert len(first) == 300, len(first)
        assert persist(table(), first)[1] == 300
        c.close()  # no Kafka commit, restart and explicitly replay from zero
        c = reader()
        replay = c.consume(300, timeout=8)
        assert len(replay) == 300
        assert flush(c, table(), replay, db=Path(temp) / "catalog.db") == 0
        offsets = c.committed([TopicPartition(t, 0) for t in TOPICS], timeout=5)
        assert [p.offset for p in offsets] == [100] * 3, offsets
        c.close()
        stored = table().scan().to_arrow().to_pylist()
        assert len(stored) == 300
        assert {(r["topic"], r["koffset"]): r["payload"] for r in stored} == expected
        assert all(
            r["headers"]
            == [{"name": "test", "value": b"one"}, {"name": "test", "value": b"two"}]
            and r["key"] == r["topic"][4:].encode()
            for r in stored
        )
        assert any(
            x["Key"].endswith(".parquet")
            for x in s3.list_objects_v2(Bucket="monimo-test")["Contents"]
        )
        print(
            "mock Kafka + Moto S3 | 300 written, 300 replayed, 0 extra rows | offsets",
            offsets,
        )
        # main uses one raw topic. All three events arrive now, including an old one.
        import time

        from test_tier import LocalHot, logs
        from tier import WEEK, query

        now = time.time_ns()
        cut = now - WEEK
        producer.produce(
            "raw", partition=0, key="logs", value=logs(cut - 1, cut, cut + 1)
        )
        assert producer.flush(8) == 0
        c = consumer(address)
        c.assign([TopicPartition("raw", 0, 0)])
        hot = LocalHot()
        try:
            batch = c.consume(1, timeout=8)
            assert len(batch) == 1
            assert flush(c, table(), batch, hot, Path(temp) / "catalog.db") == 1
            result = query(table(), hot, cut - 2, now, now)
            assert [int(r[4]) for r in result] == [cut - 1, cut, cut + 1]
            print("raw -> Moto S3 + chDB: 3 events, no gaps or duplicates")
        finally:
            c.close()
            hot.db.close()
finally:
    server.stop()
