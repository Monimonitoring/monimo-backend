package com.monimo.ingester.inbound.kafka

import com.clickhouse.client.api.Client
import com.google.protobuf.ByteString
import com.monimo.common.kafka.RawSignal
import com.monimo.ingester.outbound.clickhouse.ClickHouseSpanStore
import com.monimo.ingester.outbound.clickhouse.insertJsonEachRow
import com.monimo.ingester.support.TestInfraConfig
import com.monimo.ingester.transform.AgentRegistry
import com.monimo.ingester.transform.LogStore
import com.monimo.ingester.transform.MetricStore
import com.monimo.ingester.transform.ServiceCatalog
import com.monimo.ingester.transform.SpanStore
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest
import io.opentelemetry.proto.trace.v1.ResourceSpans
import io.opentelemetry.proto.trace.v1.ScopeSpans
import io.opentelemetry.proto.trace.v1.Span
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.MockConsumer
import org.apache.kafka.clients.consumer.OffsetResetStrategy
import org.apache.kafka.common.TopicPartition
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.kafka.listener.ConsumerAwareRecordRecoverer
import java.nio.ByteBuffer

// 나쁜 레코드가 섞인 묶음을 **진짜 ClickHouse** 에 쪼개 넣는다 (#300, ADR #78).
// RawConsumerBatchTest 는 가짜 저장소가 던지는 예외로 같은 갈래를 본다. 여기서 보는 것은 둘이다 :
//   진짜 ClickHouse 가 깨진 줄을 거절할 때 내는 예외가 독성으로 분류되는가 (아니면 쪼개지 않고 영원히 다시 넣는다)
//   끝까지 쪼갰을 때 나쁜 레코드만 raw.dlq 로 가고 멀쩡한 것은 전부 표에 들어가는가
//
// 우리 변환기는 ClickHouse 가 거절할 줄을 만들지 않는다. 그래서 스팬 이름이 BAD 인 줄이 낀 insert 는
// 깨진 JSON 한 줄로 바꿔 보낸다 : insert 하나가 통째로 거절되고 어느 줄이 나쁜지는 안 알려 주는 것이 진짜와 같다
//
// 묶음 크기는 환경변수 SPLIT_BENCH=500 으로 키운다. 걸린 시간과 insert 횟수를 찍는다 (최악 : 나쁜 레코드가 하나 걸러 하나).
// 실측(#300) : 500개 묶음은 docs/seungjo/300-dlq-poison-only/README.md
@SpringBootTest
@Import(TestInfraConfig::class)
class RawConsumerSplitTest(
    store: ClickHouseSpanStore,
    client: Client,
) : BehaviorSpec({

    val size = System.getenv("SPLIT_BENCH")?.toIntOrNull() ?: 16
    val partition = TopicPartition(RawSignal.TRACES.topic, 0)
    val run = System.nanoTime() // 다른 회차 · 다른 시험의 줄과 섞이지 않게

    fun record(offset: Long, bad: Boolean): ConsumerRecord<String, ByteArray> {
        val span = Span.newBuilder()
            .setTraceId(ByteString.copyFrom(ByteBuffer.allocate(16).putLong(run).putLong(offset).array()))
            .setSpanId(ByteString.copyFrom(ByteBuffer.allocate(8).putLong(offset).array()))
            .setName(if (bad) "BAD" else "split-$run")
            .setStartTimeUnixNano(System.currentTimeMillis() * 1_000_000)
        val request = ExportTraceServiceRequest.newBuilder()
            .addResourceSpans(ResourceSpans.newBuilder().addScopeSpans(ScopeSpans.newBuilder().addSpans(span)))
            .build()
        return ConsumerRecord(partition.topic(), partition.partition(), offset, RawSignal.TRACES.key, request.toByteArray())
    }

    Given("하나 걸러 하나가 ClickHouse 에 거절되는 ${size}개 묶음 (쪼개기의 최악)") {
        var inserts = 0
        val spanStore = SpanStore { rows, token ->
            inserts++
            if (rows.any { it.spanName == "BAD" }) client.insertJsonEachRow("monimo.spans", listOf("{\"trace_id\": [깨진 줄"), token) else store.save(rows, token)
        }
        val dlq = mutableListOf<Long>()
        val kafka = MockConsumer<String, ByteArray>(OffsetResetStrategy.EARLIEST).apply { assign(listOf(partition)) }
        val registry = SimpleMeterRegistry()
        val consumer = RawConsumer(
            RawConsumeCounter(registry), spanStore, MetricStore { _, _ -> }, LogStore { _, _ -> }, AgentRegistry { }, ServiceCatalog { emptySet() },
            BatchBoundary(), ConsumerAwareRecordRecoverer { record, _, _ -> dlq += record.offset() }, RetryMeter(registry),
        )
        val first = 5000L
        val records = (first until first + size).map { record(it, bad = (it - first) % 2 == 0L) }

        When("넣으면") {
            val started = System.nanoTime()
            consumer.onBatch(records, kafka)
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            println("SPLIT_BENCH size=$size inserts=$inserts elapsed_ms=$elapsedMs")

            Then("나쁜 레코드만 raw.dlq 로 간다") {
                dlq shouldContainExactly (first until first + size step 2).toList()
            }
            Then("멀쩡한 레코드는 전부 표에 한 줄씩 들어간다") {
                val count = client.queryAll("SELECT count() FROM monimo.spans WHERE span_name = 'split-$run'").first().getLong(1)
                count shouldBe (size / 2).toLong()
            }
            Then("커밋이 묶음 끝으로 넘어간다") {
                kafka.committed(setOf(partition)).values.single().offset() shouldBe first + size
            }
        }
    }
})
