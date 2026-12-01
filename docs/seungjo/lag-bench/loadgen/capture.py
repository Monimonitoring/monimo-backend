"""쇼핑몰 실데이터를 Kafka 에서 떠 둔다 (부하 도구의 원본).

raw.traces · raw.metrics · raw.logs 의 최근 레코드에서 쇼핑몰 서비스 넷(shop-*)이 보낸 것만 골라
신호 · 서비스별로 /templates/<신호>/<서비스>-<번호>.bin 에 OTLP 바이트 그대로 저장한다.
레코드 값 = Collector 가 받은 Export*ServiceRequest 바이트 그대로다 (ADR #65). 로컬 샘플링이 100% 라 에이전트가 보낸 요청과 같다.

사용 : python capture.py --per-service 5 --scan 3000
"""
import argparse
import os

from kafka import KafkaConsumer, TopicPartition
from opentelemetry.proto.collector.logs.v1.logs_service_pb2 import ExportLogsServiceRequest
from opentelemetry.proto.collector.metrics.v1.metrics_service_pb2 import ExportMetricsServiceRequest
from opentelemetry.proto.collector.trace.v1.trace_service_pb2 import ExportTraceServiceRequest

SHOP = ("shop-gateway", "shop-order", "shop-inventory", "shop-payment")
SIGNALS = {
    "traces": (ExportTraceServiceRequest, "resource_spans"),
    "metrics": (ExportMetricsServiceRequest, "resource_metrics"),
    "logs": (ExportLogsServiceRequest, "resource_logs"),
}


def service_of(resource) -> str:
    for kv in resource.attributes:
        if kv.key == "service.name":
            return kv.value.string_value
    return ""


def main() -> None:
    p = argparse.ArgumentParser()
    p.add_argument("--bootstrap", default="kafka:29092")
    p.add_argument("--out", default="/templates")
    p.add_argument("--per-service", type=int, default=5, help="신호 · 서비스마다 몇 개를 떠 두나")
    p.add_argument("--scan", type=int, default=3000, help="토픽 끝에서 몇 레코드를 거슬러 읽나")
    a = p.parse_args()

    consumer = KafkaConsumer(bootstrap_servers=a.bootstrap, enable_auto_commit=False, group_id=None,
                             consumer_timeout_ms=5000)
    for signal, (cls, field) in SIGNALS.items():
        tp = TopicPartition(f"raw.{signal}", 0)
        consumer.assign([tp])
        end = consumer.end_offsets([tp])[tp]
        consumer.seek(tp, max(end - a.scan, 0))
        saved = {s: 0 for s in SHOP}
        os.makedirs(f"{a.out}/{signal}", exist_ok=True)
        for record in consumer:
            req = cls.FromString(record.value)
            groups = getattr(req, field)
            # 한 요청 = 에이전트 하나라 resource 가 하나뿐이다. 그 서비스가 쇼핑몰이면 저장
            names = {service_of(g.resource) for g in groups}
            if len(names) != 1:
                continue
            name = names.pop()
            if name in saved and saved[name] < a.per_service:
                with open(f"{a.out}/{signal}/{name}-{saved[name]:02d}.bin", "wb") as f:
                    f.write(record.value)
                saved[name] += 1
            if all(v >= a.per_service for v in saved.values()) or record.offset >= end - 1:
                break
        print(f"{signal}: {saved}")


if __name__ == "__main__":
    main()
