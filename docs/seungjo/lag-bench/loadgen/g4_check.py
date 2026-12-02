# G4 대조 : Kafka raw.traces 의 [start, end) 구간에 실린 스팬을 다 세어 기대값을 만든다 (#292).
# ClickHouse 쪽 숫자와 비교하는 일은 g4.sh 가 한다.
#   python g4_check.py --start 1000 --end 2000 --out /out/expected.tsv
import argparse
from kafka import KafkaConsumer, TopicPartition
from opentelemetry.proto.collector.trace.v1.trace_service_pb2 import ExportTraceServiceRequest

p = argparse.ArgumentParser()
p.add_argument("--bootstrap", default="kafka:29092")
p.add_argument("--topic", default="raw.traces")
p.add_argument("--start", type=int, required=True)
p.add_argument("--end", type=int, required=True)
p.add_argument("--out", required=True)
a = p.parse_args()

tp = TopicPartition(a.topic, 0)
c = KafkaConsumer(bootstrap_servers=a.bootstrap, enable_auto_commit=False, group_id=None,
                  max_partition_fetch_bytes=16 * 1024 * 1024, consumer_timeout_ms=20000)
c.assign([tp])
c.seek(tp, a.start)
records = spans = 0
seen = set()
dup_in_kafka = 0
with open(a.out, "w") as f:
    for msg in c:
        if msg.offset >= a.end:
            break
        records += 1
        req = ExportTraceServiceRequest.FromString(msg.value)
        for rs in req.resource_spans:
            for ss in rs.scope_spans:
                for sp in ss.spans:
                    key = sp.trace_id.hex() + sp.span_id.hex()
                    if key in seen:
                        dup_in_kafka += 1
                        continue
                    seen.add(key)
                    spans += 1
                    f.write(f"{sp.trace_id.hex()}\t{sp.span_id.hex()}\n")
        if msg.offset == a.end - 1:
            break
print(f"records\t{records}\nexpected_spans\t{spans}\ndup_in_kafka\t{dup_in_kafka}")
