package com.monimo.ingester.inbound.kafka

import com.monimo.common.kafka.RawHeaders // 봉투 메모(헤더) 이름 약속
import com.monimo.common.kafka.RawSignal // 토픽 이름 · 키 약속 (Collector 가 넣을 때 쓴 것과 같은 파일)
import com.monimo.ingester.transform.AgentRegistry // 처음 본 파드를 명단에 올리는 곳
import com.monimo.ingester.transform.AgentSighting
import com.monimo.ingester.transform.LogStore
import com.monimo.ingester.transform.LogTranslator
import com.monimo.ingester.transform.MetricStore
import com.monimo.ingester.transform.MetricTranslator
import com.monimo.ingester.transform.PeerServiceResolver // 비어 있는 peer_service 를 호출 대상 주소에서 채움
import com.monimo.ingester.transform.ServiceCatalog // 감시 중인 서비스 이름 목록 (PG, 캐시)
import com.monimo.ingester.transform.SpanStore // 저장하는 곳 (무엇으로 저장하는지는 모른다)
import com.monimo.ingester.transform.SpanTranslator // OTLP → 우리 모델 변환
import com.monimo.ingester.transform.sighting // resource → "이 파드를 봤다" 기록
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest
import org.apache.kafka.clients.consumer.ConsumerRecord // Kafka 에서 꺼낸 메시지 한 개 (키 · 값 · 오프셋)
import org.slf4j.LoggerFactory
import io.opentelemetry.proto.resource.v1.Resource
import com.monimo.common.kafka.RawTopics // 토픽 이름 상수 셋 (애너테이션은 컴파일 상수만 받는다)
import org.springframework.kafka.annotation.KafkaListener // "이 함수가 토픽을 구독한다" 표시
import org.springframework.kafka.annotation.KafkaListeners // 같은 함수에 리스너를 여럿 붙일 때
import org.springframework.stereotype.Component
import java.time.Instant

// raw 토픽에서 꺼내 protobuf 로 풀고, 우리 모델로 옮겨 ClickHouse 에 넣는 곳. 세 신호 모두.
// 넣은 뒤에는 그 신호를 보낸 파드를 PG agents 표에 등록한다 (처음 보는 파드만).
//
// Collector 와 정확히 대칭이다:
//   Collector      request.toByteArray()  → Kafka        (넣을 때 객체를 바이트로)
//   Ingester  Kafka → parseFrom(record.value())     (꺼낼 때 바이트를 다시 객체로)
@Component
class RawConsumer(
    private val counter: RawConsumeCounter, // 카운터는 스프링이 넣어 준다
    // 포트 셋. 실제로 들어오는 것은 ClickHouse*Store 지만 이 클래스는 그걸 모른다
    private val spanStore: SpanStore,
    private val metricStore: MetricStore,
    private val logStore: LogStore,
    private val agentRegistry: AgentRegistry, // PG 쪽 포트. 구현은 PostgresAgentRegistry 지만 이 클래스는 모른다
    private val serviceCatalog: ServiceCatalog, // PG 쪽 포트. 서비스 이름 목록 (읽기 전용)
) {

    // 스프링이 알아서 소비자를 만들어 메시지를 하나씩 이 함수에 넣어 준다.
    // 그룹 이름(ingester) · 바이트로 읽기 · 처음부터 읽기는 application.yml 의 spring.kafka.consumer 가 정한다
    //
    // 토픽 셋을 **리스너 셋**으로 받는다 (ADR #74 · #281). 한 리스너에 토픽 셋을 주면 컨테이너가 하나라
    // 스레드도 하나이고, 한 신호가 느리면 나머지 둘이 그 스레드를 기다린다. 컨테이너를 셋으로 두면
    // 스레드가 셋이고, 에러 핸들러의 pause(ContainerPausingBackOffHandler)도 막힌 신호의 컨테이너만 멈춘다
    //
    // idIsGroup = false 인 이유 : id 만 주면 스프링이 그것을 **컨슈머 그룹 이름으로도** 쓴다.
    // 그러면 그룹이 셋으로 갈라져 application.yml 의 group-id(ingester)가 무시되고
    // lag 을 보는 자리(docs/kafka-reprocess/experiments/reprocess_exp.sh)가 어긋난다.
    // 그룹 분리는 이번 범위가 아니다 : 토픽 · 스레드 · pause 만 가른다
    @KafkaListeners(
        KafkaListener(id = "raw-traces", idIsGroup = false, topics = [RawTopics.TRACES]),
        KafkaListener(id = "raw-metrics", idIsGroup = false, topics = [RawTopics.METRICS]),
        KafkaListener(id = "raw-logs", idIsGroup = false, topics = [RawTopics.LOGS]),
    )
    fun onMessage(record: ConsumerRecord<String, ByteArray>) {
        val signal = RawSignal.fromKey(record.key()) // 키("traces") → 항목(TRACES). 모르는 키면 예외가 난다

        // 신호별로 알맞은 protobuf 로 풀고 → 변환 → 저장. enum 이라 세 경우를 다 다뤘는지 컴파일러가 검사해 준다.
        //
        // 카운터는 Collector 와 같은 단위로 센다 (스팬 수 · 메트릭 수 · 레코드 수). check-pipeline.sh 가 두 숫자를 대조하기 때문이다.
        // 메트릭은 "줄 수" 와 "메트릭 수" 가 다르다 — 히스토그램 하나가 .count · .sum · .min · .max 4줄이 된다. 줄 수는 로그에만 남긴다
        // 적재하면서 이 메시지에 실려 온 resource 목록을 같이 모아 둔다. 파드 등록 재료다
        val resources: List<Resource>
        val count = when (signal) {
            RawSignal.TRACES -> {
                val request = ExportTraceServiceRequest.parseFrom(record.value())
                // 변환 → peer_service 채움 → 저장. 채우는 자리가 save 앞이어야 Service map MV 가 SERVICE 로 분류한다 (#83)
                // Kafka 에 넣은 시각을 줄마다 붙인다 (ADR #75). 수집 지연의 앞 토막(에이전트 · Collector)을 재는 칸이다
                val publishedAt = record.publishedAt()
                val rows = PeerServiceResolver.fill(SpanTranslator.toRows(request), serviceCatalog.activeNames())
                    .map { it.copy(publishedAt = publishedAt) }
                spanStore.save(rows)
                resources = request.resourceSpansList.map { it.resource }
                rows.size // 스팬 1개 = 1줄이라 줄 수가 곧 스팬 수
            }

            RawSignal.METRICS -> {
                val request = ExportMetricsServiceRequest.parseFrom(record.value())
                val rows = MetricTranslator.toRows(request)
                metricStore.save(rows)
                resources = request.resourceMetricsList.map { it.resource }
                log.debug("metrics {}개 → metrics_raw {}줄", request.metricCount(), rows.size)
                request.metricCount()
            }

            RawSignal.LOGS -> {
                val request = ExportLogsServiceRequest.parseFrom(record.value())
                val rows = LogTranslator.toRows(request)
                logStore.save(rows)
                resources = request.resourceLogsList.map { it.resource }
                rows.size // 레코드 1개 = 1줄
            }
        }

        // 적재 뒤에 등록한다. PG 가 죽어도 ClickHouse 적재는 되어야 하기 때문이다.
        // 등록은 어댑터 안에서 실패를 잡아 로그와 카운터만 남기므로, 여기서 메시지 처리가 멈추지 않는다
        agentRegistry.register(sightingsOf(resources, record.peerAddress()))

        counter.consumed(signal, count) // 센다
        // 오프셋 = 토픽 안에서 이 메시지의 자리 번호. 어디까지 읽었는지 추적할 때 쓴다
        log.debug("raw 소비: {} {}건 (오프셋 {})", signal.key, count, record.offset())
    }

    // resource 마다 "이 파드를 봤다" 기록 하나. 본 시각은 지금으로 둔다 (신호 안의 시각은 에이전트 시계라 믿지 않는다)
    private fun sightingsOf(resources: List<Resource>, peerAddress: String?): List<AgentSighting> {
        val now = Instant.now()
        return resources.map { it.sighting(now, peerAddress) }
    }

    // 요청 안의 메트릭 개수. Collector(OtlpExportServices)가 세는 것과 같은 식
    private fun ExportMetricsServiceRequest.metricCount(): Int =
        resourceMetricsList.sumOf { rm -> rm.scopeMetricsList.sumOf { it.metricsCount } }

    private companion object {
        val log = LoggerFactory.getLogger(RawConsumer::class.java) // 클래스가 있으니 클래스를 넘긴다 (로거 이름 자동)
    }
}

// 봉투 메모에서 보낸 쪽 주소를 꺼낸다. Collector 가 gRPC 연결에서 읽어 붙여 준 값이다 (ADR `#63`).
//
// 메모가 없으면 null 이다 : 옛 Collector 가 넣은 메시지 · 점검 스크립트(telemetrygen)가 직접 넣은 메시지가 그렇다.
// 그때도 적재와 등록은 그대로 돌고 주소 칸만 비어 있다.
//
// 한 메시지 = 한 gRPC 호출 = 에이전트 하나라, 안에 resource 가 여럿이어도 전부 같은 파드의 것이다.
// 그래서 메모 하나를 모든 목격에 나눠 준다. 중간에 다른 Collector 를 끼우면 깨지는 전제인데 우리는 끼우지 않는다.
//
// 클래스 밖에 둔 이유 : 컨테이너를 띄우지 않고 레코드 하나로 시험한다 (RawErrorHandlerConfig.backOffFor 와 같은 이유)
// 레코드에 붙은 시각. 토픽 기본(CreateTime)이라 Collector 의 프로듀서가 보낸 시각이다.
// 모름(null)으로 두는 경우 둘 (표에는 1970, 수집 지연 계산은 published_at > 0 만 보므로 저절로 빠진다) :
//   시각이 없는 레코드 (옛 형식 · 직접 만든 레코드는 -1 로 온다)
//   DLQ 에서 되넣은 레코드 (#195). 되넣는 잡이 다시 보내면 Kafka 가 되넣은 시각을 붙여서, 그대로 적으면
//   사흘 뒤 되넣은 스팬의 수집 지연이 「사흘」로 계산된다. 수집이 늦은 게 아니라 사람이 기다린 시간이다.
//   되넣은 레코드는 에러 처리기가 붙이고 되넣는 잡이 남겨 둔 x-dlq-attempt 헤더로 알아본다 (ADR #75 ⑦).
//   스팬 자체의 시각(start_time)은 그대로라 화면 · 집계에는 원래 시간대로 들어간다
internal fun ConsumerRecord<String, ByteArray>.publishedAt(): Instant? {
    if (headers().lastHeader(RawErrorHandlerConfig.HEADER_ATTEMPT) != null) return null
    return timestamp().takeIf { it >= 0 }?.let(Instant::ofEpochMilli)
}

internal fun ConsumerRecord<String, ByteArray>.peerAddress(): String? =
    headers().lastHeader(RawHeaders.PEER_ADDRESS)?.value()?.toString(Charsets.UTF_8)?.takeIf { it.isNotBlank() }
