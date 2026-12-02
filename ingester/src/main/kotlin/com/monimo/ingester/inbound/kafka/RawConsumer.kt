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
import org.apache.kafka.clients.consumer.Consumer // 컨슈머 자체. 커밋을 직접 할 때 쓴다
import org.apache.kafka.clients.consumer.ConsumerRecord // Kafka 에서 꺼낸 메시지 한 개 (키 · 값 · 오프셋)
import org.apache.kafka.common.TopicPartition
import org.springframework.kafka.listener.ConsumerAwareRecordRecoverer
import org.springframework.kafka.listener.ConsumerSeekAware // 파티션을 받거나 잃을 때 알려 준다
import com.monimo.ingester.transform.LogRow
import com.monimo.ingester.transform.MetricRow
import com.monimo.ingester.transform.SpanRow
import org.slf4j.LoggerFactory
import io.opentelemetry.proto.resource.v1.Resource
import com.monimo.common.kafka.RawTopics // 토픽 이름 상수 셋 (애너테이션은 컴파일 상수만 받는다)
import org.springframework.kafka.annotation.KafkaListener // "이 함수가 토픽을 구독한다" 표시
import org.springframework.kafka.annotation.KafkaListeners // 같은 함수에 리스너를 여럿 붙일 때
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

// raw 토픽에서 꺼내 protobuf 로 풀고, 우리 모델로 옮겨 ClickHouse 에 넣는 곳. 세 신호 모두.
// 넣은 뒤에는 그 신호를 보낸 파드를 PG agents 표에 등록한다 (처음 보는 파드만).
//
// Collector 와 정확히 대칭이다:
//   Collector      request.toByteArray()  → Kafka        (넣을 때 객체를 바이트로)
//   Ingester  Kafka → parseFrom(record.value())     (꺼낼 때 바이트를 다시 객체로)
//
// **poll 한 번에 받은 레코드를 insert 한 번으로 넣는다** (#292, ADR #75 3단계).
// 전에는 레코드마다 insert 를 보내고 답(약 60ms)을 기다려서 처리 능력이 초당 14 ~ 17 레코드에서 멈췄다
// (docs/seungjo/lag-bench/ramp.md). 묶으면 그 기다림을 레코드 여럿이 나눠 낸다.
// poll 은 묶음이 찰 때까지 기다리지 않는다 : 쌓인 만큼 바로 돌려주므로 한가할 때는 작은 묶음이 바로 나간다
@Component
class RawConsumer(
    private val counter: RawConsumeCounter, // 카운터는 스프링이 넣어 준다
    // 포트 셋. 실제로 들어오는 것은 ClickHouse*Store 지만 이 클래스는 그걸 모른다
    private val spanStore: SpanStore,
    private val metricStore: MetricStore,
    private val logStore: LogStore,
    private val agentRegistry: AgentRegistry, // PG 쪽 포트. 구현은 PostgresAgentRegistry 지만 이 클래스는 모른다
    private val serviceCatalog: ServiceCatalog, // PG 쪽 포트. 서비스 이름 목록 (읽기 전용)
    private val boundary: BatchBoundary, // 묶음의 경계를 Kafka 에 적어 두는 곳
    private val dlq: ConsumerAwareRecordRecoverer, // 레코드 하나를 raw.dlq 로 보내는 담당 (RawErrorHandlerConfig)
    private val retry: RetryProperties, // 못 들어가는 묶음을 얼마나 버티다 raw.dlq 로 보내나
) : ConsumerSeekAware {

    // 못 들어가고 있는 묶음과 처음 실패한 시각. 파티션마다 하나다 (묶음은 순서대로 넣으므로 막힌 것은 늘 하나뿐이다)
    private val failing = ConcurrentHashMap<TopicPartition, Failing>()

    // 지금 시각. 시험에서 시간을 돌려 보려고 바꿀 수 있게 뒀다
    internal var now: () -> Instant = Instant::now

    // 스프링이 알아서 소비자를 만들어 poll 한 번에 받은 레코드를 통째로 이 함수에 넣어 준다 (spring.kafka.listener.type: batch).
    // 그룹 이름(ingester) · 바이트로 읽기 · 처음부터 읽기 · 한 번에 받는 개수는 application.yml 의 spring.kafka.consumer 가 정한다
    //
    // 토픽 셋을 **리스너 셋**으로 받는다 (ADR #74 · #281). 한 리스너에 토픽 셋을 주면 컨테이너가 하나라
    // 스레드도 하나이고, 한 신호가 느리면 나머지 둘이 그 스레드를 기다린다. 컨테이너를 셋으로 두면
    // 스레드가 셋이고, 한 신호가 재시도로 멈춰도 나머지 둘은 계속 돈다
    //
    // idIsGroup = false 인 이유 : id 만 주면 스프링이 그것을 **컨슈머 그룹 이름으로도** 쓴다.
    // 그러면 그룹이 셋으로 갈라져 application.yml 의 group-id(ingester)가 무시되고
    // lag 을 보는 자리(docs/kafka-reprocess/experiments/reprocess_exp.sh)가 어긋난다.
    // 그룹 분리는 이번 범위가 아니다 : 토픽 · 스레드만 가른다
    //
    // 커밋은 스프링이 아니라 여기서 직접 한다 (ack-mode: MANUAL). insert **전에** 묶음의 끝을 적어야 하기 때문이다 (BatchBoundary).
    // 그래서 consumer 를 같이 받는다. 이 함수는 컨슈머 스레드에서 불리므로 consumer 를 여기서 써도 된다
    @KafkaListeners(
        KafkaListener(id = "raw-traces", idIsGroup = false, topics = [RawTopics.TRACES]),
        KafkaListener(id = "raw-metrics", idIsGroup = false, topics = [RawTopics.METRICS]),
        KafkaListener(id = "raw-logs", idIsGroup = false, topics = [RawTopics.LOGS]),
    )
    fun onBatch(records: List<ConsumerRecord<String, ByteArray>>, consumer: Consumer<*, *>) {
        // 파티션마다 따로 묶는다. 이름표와 커밋이 파티션 단위라서다. 지금은 토픽마다 파티션이 1개라 늘 한 덩어리다
        // 우리 것이 아닌 파티션의 레코드는 버린다. 재시도로 기다리는 사이 리밸런스가 나면, 스프링이 다시 넘겨주는
        // 옛 레코드에 이미 다른 Ingester 로 넘어간 파티션의 것이 섞여 있다. 넣으면 그쪽과 겹친다
        val mine = consumer.assignment()
        val byPartition = records.groupBy { TopicPartition(it.topic(), it.partition()) }.filterKeys { it in mine }
        try {
            byPartition.forEach { (partition, polled) ->
                // 보통은 받은 것 전체가 묶음 하나다. 죽었다 다시 뜬 직후에만 메모대로 잘려 둘이 되거나, 더 기다리느라 0개가 된다
                boundary.cut(consumer, partition, polled).forEach { batch -> load(consumer, partition, batch) }
            }
        } catch (e: Exception) {
            // 예외는 그대로 올린다. 에러 핸들러가 기다렸다가 **같은 레코드로** 이 함수를 다시 부른다 (RawErrorHandlerConfig).
            // 그때 Kafka 에서 커밋 자리와 메모를 다시 읽게 한다. 앞 poll 에서 받아 들고 있던 레코드는 버리지 않는다
            boundary.forget(byPartition.keys)
            throw e
        }
    }

    // 묶음 하나를 넣는다. 순서가 곧 규칙이다 :
    //   ① 끝을 적는다 → ② 넣는다 → ③ 못 넣은 레코드를 raw.dlq 로 보낸다 → ④ 커밋한다
    // 어디서 죽어도 다시 뜨면 ① 의 메모대로 같은 묶음이 만들어지고, ② 는 같은 이름표라 ClickHouse 가 버린다.
    // ③ 을 ② 뒤에 두는 이유 : ② 가 일시 장애로 재시도되는 동안 같은 레코드를 raw.dlq 에 여러 번 보내지 않으려고.
    // (③ 과 ④ 사이에서 죽으면 raw.dlq 에는 같은 레코드가 두 번 남는다. 유실보다 낫다고 보고 둔다)
    private fun load(consumer: Consumer<*, *>, partition: TopicPartition, batch: List<ConsumerRecord<String, ByteArray>>) {
        val first = batch.first().offset()
        val last = batch.last().offset()
        if (!boundary.open(consumer, partition, first, last)) return // 파티션이 넘어갔다

        // 레코드마다 풀고 변환한다. 여기서 나는 예외는 그 레코드만의 문제다 (바이트가 깨짐 · 모르는 키 · 변환기 버그).
        // 같은 바이트로 같은 계산을 다시 해도 결과가 같으므로 기다리지 않고 바로 raw.dlq 로 보낸다
        val bad = mutableListOf<Pair<ConsumerRecord<String, ByteArray>, Exception>>()
        val translated = batch.mapNotNull { record ->
            try {
                translate(record)
            } catch (e: Exception) {
                bad += record to e
                null
            }
        }

        // 신호마다 표가 다르다. 토픽이 신호별이라 늘 한 묶음이지만, 신호는 토픽이 아니라 키로 정하므로 키로 가른다
        val stored = mutableListOf<Translated>()
        val splits = Splits()
        try {
            translated.groupBy { it.signal }.forEach { (signal, items) -> insert(partition, signal, items, bad, stored, splits) }
            failing.remove(partition)
        } catch (e: Exception) {
            // 묶음이 못 들어갔다 (ClickHouse 가 죽음 · 느림 · 모르는 실패). 버티는 시간이 남았으면 예외를 올린다 :
            // 에러 핸들러가 기다렸다가 같은 레코드로 다시 부른다. 시간을 다 썼으면 **이 묶음에서 못 넣은 것만** raw.dlq 로 보내고 넘어간다.
            // 이미 넣은 조각은 보내지 않는다 : raw.dlq 를 거쳐 되넣으면 새 이름표를 받아 두 번 들어간다
            if (!exhausted(partition, first, e)) throw e
            val handled = (stored.map { it.record.offset() } + bad.map { it.first.offset() }).toSet()
            val left = batch.filter { it.offset() !in handled }
            log.error("{} 오프셋 {} ~ {} 를 버티는 시간 안에 못 넣었다. {}레코드를 raw.dlq 로 보낸다", partition, first, last, left.size, e)
            left.forEach { bad += it to e }
        }

        bad.sortedBy { it.first.offset() }.forEach { (record, cause) -> dlq.accept(record, consumer, cause) }

        if (!boundary.close(consumer, partition, last + 1)) return // 넣었지만 커밋을 못 했다. 받은 쪽이 다시 넣고(버려진다) 센다

        // 적재 뒤에 등록한다. PG 가 죽어도 ClickHouse 적재는 되어야 하기 때문이다.
        // 등록은 어댑터 안에서 실패를 잡아 로그와 카운터만 남기므로, 여기서 처리가 멈추지 않는다.
        // 묶음마다 한 번만 부른다 : 같은 파드가 묶음 안에 여러 번 나와도 PG 를 한 번만 본다
        agentRegistry.register(stored.flatMap { it.sightings })
        stored.groupBy { it.signal }.forEach { (signal, items) -> counter.consumed(signal, items.sumOf { it.count }) }
        log.debug("raw 소비: {} 오프셋 {} ~ {} ({}레코드, raw.dlq {}건)", partition, first, last, batch.size, bad.size)
    }

    // 이 묶음이 버티는 시간을 다 썼나. 처음 실패한 시각부터 잰다 (ADR #51 의 세 단 : 일시 장애 10분 · 모르는 실패 1분).
    // 시각은 메모리에만 있다. Ingester 가 다시 뜨면 처음부터 다시 잰다 : 안전한 쪽(더 기다림)이다
    private fun exhausted(partition: TopicPartition, first: Long, failure: Exception): Boolean {
        val at = now()
        val since = failing.compute(partition) { _, old -> old?.takeIf { it.first == first } ?: Failing(first, at) }!!.since
        val limit = if (FailureClassifier.classify(failure) == FailureClass.TRANSIENT) retry.transientMaxElapsed else retry.unknownMaxElapsed
        if (Duration.between(since, at) < limit) return false
        failing.remove(partition)
        return true
    }

    // 한 신호의 레코드들을 insert 한 번으로 넣는다. 넣은 것은 stored 에, 나쁜 것은 bad 에 더한다.
    //
    // ClickHouse 가 **데이터가 틀렸다** 고 거절하면(FailureClass.POISON) 묶음 전체가 안 들어간다. 어느 레코드가 나쁜지는 알려 주지 않는다.
    // 그래서 반으로 나눠 다시 넣는다. 나쁜 레코드가 하나면 500개 묶음도 insert 약 18번(2 × log₂500)으로 그 하나를 찾는다.
    // 하나씩 500번 넣지 않는 이유 : ClickHouse 가 기억하는 이름표는 표마다 최근 100개다 (#187). 500번 넣다가 죽으면
    // 앞쪽 이름표가 기억에서 밀려나 다시 뜬 뒤 중복이 된다.
    // 나쁜 레코드가 많으면 반씩 나눠도 조각이 많아진다. 그래서 들어간 조각 수에 한도(MAX_PIECES)를 두고,
    // 넘으면 더 쪼개지 않고 거절된 조각을 통째로 raw.dlq 로 보낸다.
    // 나누는 자리가 늘 가운데라, 같은 묶음이면 다시 해도 같은 조각 · 같은 이름표가 나온다
    //
    // 그 밖의 실패(ClickHouse 가 죽음 · 느림 · 모르는 실패)는 쪼개도 똑같이 실패하므로 그대로 올린다
    private fun insert(
        partition: TopicPartition,
        signal: RawSignal,
        items: List<Translated>,
        bad: MutableList<Pair<ConsumerRecord<String, ByteArray>, Exception>>,
        stored: MutableList<Translated>,
        splits: Splits,
    ) {
        if (items.isEmpty()) return
        try {
            save(signal, items, DedupToken.of(partition, items.first().record.offset(), items.last().record.offset()))
            stored += items
            splits.pieces++
        } catch (e: Exception) {
            if (FailureClassifier.classify(e) != FailureClass.POISON) throw e
            if (items.size == 1 || splits.pieces >= MAX_PIECES) {
                items.forEach { bad += it.record to e }
                return
            }
            val middle = items.size / 2
            insert(partition, signal, items.subList(0, middle), bad, stored, splits)
            insert(partition, signal, items.subList(middle, items.size), bad, stored, splits)
        }
    }

    private fun save(signal: RawSignal, items: List<Translated>, token: String) = when (signal) {
        RawSignal.TRACES -> spanStore.save(items.flatMap { (it.rows as Rows.Spans).rows }, token)
        RawSignal.METRICS -> metricStore.save(items.flatMap { (it.rows as Rows.Metrics).rows }, token)
        RawSignal.LOGS -> logStore.save(items.flatMap { (it.rows as Rows.Logs).rows }, token)
    }

    // 레코드 하나를 풀어 우리 모델로 옮긴다. 저장은 하지 않는다.
    // 신호별로 알맞은 protobuf 로 푼다. enum 이라 세 경우를 다 다뤘는지 컴파일러가 검사해 준다.
    //
    // count 는 Collector 와 같은 단위로 센다 (스팬 수 · 메트릭 수 · 로그 레코드 수). check-pipeline.sh 가 두 숫자를 대조하기 때문이다.
    // 메트릭은 "줄 수" 와 "메트릭 수" 가 다르다 : 히스토그램 하나가 .count · .sum · .min · .max 4줄이 된다
    private fun translate(record: ConsumerRecord<String, ByteArray>): Translated {
        val signal = RawSignal.fromKey(record.key()) // 키("traces") → 항목(TRACES). 모르는 키면 예외가 난다
        val resources: List<Resource>
        val rows: Rows
        val count: Int
        when (signal) {
            RawSignal.TRACES -> {
                val request = ExportTraceServiceRequest.parseFrom(record.value())
                // 변환 → peer_service 채움. 채우는 자리가 저장 앞이어야 Service map MV 가 SERVICE 로 분류한다 (#83)
                // Kafka 에 넣은 시각을 줄마다 붙인다 (ADR #75). 수집 지연의 앞 토막(에이전트 · Collector)을 재는 칸이다
                val publishedAt = record.publishedAt()
                val spans = PeerServiceResolver.fill(SpanTranslator.toRows(request), serviceCatalog.activeNames())
                    .map { it.copy(publishedAt = publishedAt) }
                resources = request.resourceSpansList.map { it.resource }
                rows = Rows.Spans(spans)
                count = spans.size // 스팬 1개 = 1줄이라 줄 수가 곧 스팬 수
            }

            RawSignal.METRICS -> {
                val request = ExportMetricsServiceRequest.parseFrom(record.value())
                resources = request.resourceMetricsList.map { it.resource }
                rows = Rows.Metrics(MetricTranslator.toRows(request))
                count = request.metricCount()
            }

            RawSignal.LOGS -> {
                val request = ExportLogsServiceRequest.parseFrom(record.value())
                val logs = LogTranslator.toRows(request)
                resources = request.resourceLogsList.map { it.resource }
                rows = Rows.Logs(logs)
                count = logs.size // 레코드 1개 = 1줄
            }
        }
        // resource 마다 "이 파드를 봤다" 기록 하나. 본 시각은 지금으로 둔다 (신호 안의 시각은 에이전트 시계라 믿지 않는다)
        val now = Instant.now()
        val peerAddress = record.peerAddress()
        return Translated(record, signal, rows, resources.map { it.sighting(now, peerAddress) }, count)
    }

    // 파티션을 새로 받거나 잃으면 BatchBoundary 가 알던 것을 버린다.
    // 그사이 다른 Ingester 가 그 파티션에 메모를 적고 죽었을 수 있다. 버려야 다음 묶음에서 Kafka 에 다시 묻는다
    override fun onPartitionsAssigned(assignments: Map<TopicPartition, Long>, callback: ConsumerSeekAware.ConsumerSeekCallback) {
        boundary.reset(assignments.keys)
        assignments.keys.forEach(failing::remove)
    }

    override fun onPartitionsRevoked(partitions: Collection<TopicPartition>) {
        boundary.reset(partitions)
        partitions.forEach(failing::remove)
    }

    // 요청 안의 메트릭 개수. Collector(OtlpExportServices)가 세는 것과 같은 식
    private fun ExportMetricsServiceRequest.metricCount(): Int =
        resourceMetricsList.sumOf { rm -> rm.scopeMetricsList.sumOf { it.metricsCount } }

    // 신호마다 줄의 모양이 다르다. 한 목록에 섞어 들고 다니다가 저장할 때 신호로 가른다
    private sealed interface Rows {
        class Spans(val rows: List<SpanRow>) : Rows
        class Metrics(val rows: List<MetricRow>) : Rows
        class Logs(val rows: List<LogRow>) : Rows
    }

    // 레코드 하나를 풀어 놓은 것
    private class Translated(
        val record: ConsumerRecord<String, ByteArray>,
        val signal: RawSignal,
        val rows: Rows,
        val sightings: List<AgentSighting>,
        val count: Int,
    )

    // 못 들어가고 있는 묶음(첫 offset 으로 알아본다)과 처음 실패한 시각
    private class Failing(val first: Long, val since: Instant)

    // 묶음 하나를 쪼개 넣는 동안 들어간 조각 수
    private class Splits(var pieces: Int = 0)

    private companion object {
        // 묶음 하나에서 들어가는 조각의 한도. 이름표 기억(표마다 100개)의 절반이다 :
        // 날짜가 걸친 묶음은 조각 하나가 ClickHouse 파티션 둘에 걸쳐 기억 두 칸을 쓸 수 있다
        const val MAX_PIECES = 50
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
