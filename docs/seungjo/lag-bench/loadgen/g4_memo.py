# G4 보강 : Ingester 가 죽어 있는 동안 커밋 자리와 메모를 읽는다 (#292).
# 출력 한 줄 : "<커밋 offset>\t<메모>". 메모가 비어 있지 않으면(end=…) 메모 커밋과 마지막 커밋 사이에 죽은 것이다
#   python g4_memo.py
import argparse
from kafka import KafkaAdminClient, TopicPartition

p = argparse.ArgumentParser()
p.add_argument("--bootstrap", default="kafka:29092")
p.add_argument("--group", default="ingester")
p.add_argument("--topic", default="raw.traces")
a = p.parse_args()

admin = KafkaAdminClient(bootstrap_servers=a.bootstrap)
om = admin.list_consumer_group_offsets(a.group).get(TopicPartition(a.topic, 0))
print(f"{om.offset}\t{om.metadata or ''}" if om else "-1\t")
