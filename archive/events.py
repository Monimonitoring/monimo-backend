"""Canonical order within an OTLP export request. All timestamps are UTC nanoseconds."""

from opentelemetry.proto.collector.logs.v1.logs_service_pb2 import (
    ExportLogsServiceRequest,
)
from opentelemetry.proto.collector.metrics.v1.metrics_service_pb2 import (
    ExportMetricsServiceRequest,
)
from opentelemetry.proto.collector.trace.v1.trace_service_pb2 import (
    ExportTraceServiceRequest,
)

REQUESTS = {
    "raw.logs": ExportLogsServiceRequest,
    "raw.metrics": ExportMetricsServiceRequest,
    "raw.traces": ExportTraceServiceRequest,
}


def events(topic, payload):
    req = REQUESTS[topic].FromString(payload)
    kind = topic.split(".")[1]
    for resource in getattr(req, "resource_" + ("spans" if kind == "traces" else kind)):
        service = next(
            (
                a.value.string_value
                for a in resource.resource.attributes
                if a.key == "service.name"
            ),
            "",
        )
        for scope in getattr(
            resource, "scope_" + ("spans" if kind == "traces" else kind)
        ):
            if kind == "logs":
                for r in scope.log_records:
                    yield (
                        r.time_unix_nano or r.observed_time_unix_nano,
                        service,
                        r.severity_text,
                    )
            elif kind == "traces":
                for span in scope.spans:
                    yield span.start_time_unix_nano, service, span.name
            else:
                for metric in scope.metrics:
                    data = metric.WhichOneof("data")
                    if data:
                        for point in getattr(metric, data).data_points:
                            yield point.time_unix_nano, service, metric.name
