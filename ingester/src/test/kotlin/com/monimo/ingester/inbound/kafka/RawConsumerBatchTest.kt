package com.monimo.ingester.inbound.kafka

import com.clickhouse.client.api.ConnectionInitiationException
import com.clickhouse.client.api.ServerException
import com.monimo.common.kafka.RawSignal
import com.monimo.ingester.transform.AgentRegistry
import com.monimo.ingester.transform.LogStore
import com.monimo.ingester.transform.MetricStore
import com.monimo.ingester.transform.ServiceCatalog
import com.monimo.ingester.transform.SpanStore
import io.kotest.assertions.throwables.shouldThrow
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
import org.springframework.kafka.listener.ConsumerAwareRecordRecoverer
import java.net.UnknownHostException

// 묶음 하나를 넣는 순서와 실패했을 때의 갈래를 본다 (#292). 컨테이너 없이 돈다 :
// 저장소는 가짜(무엇을 어떤 이름표로 받았는지 적어 둔다), Kafka 는 MockConsumer(커밋 자리와 메모를 들고 있다).
// 진짜 Kafka · ClickHouse 로 끝까지 가는 것은 RawConsumerTest · RawErrorHandlerTest 가 본다
class RawConsumerBatchTest : BehaviorSpec({

    val partition = TopicPartition(RawSignal.TRACES.topic, 0)

    // 스팬 하나짜리 트레이스 레코드. 스팬 이름으로 레코드를 알아본다
    // 키는 비운다 : Collector 가 #306 부터 키 없이 보낸다
    fun record(offset: Long, spanName: String = "span-$offset", value: ByteArray? = null, key: String? = null): ConsumerRecord<String, ByteArray> {
        val request = ExportTraceServiceRequest.newBuilder()
            .addResourceSpans(ResourceSpans.newBuilder().addScopeSpans(ScopeSpans.newBuilder().addSpans(Span.newBuilder().setName(spanName))))
            .build()
        return ConsumerRecord(partition.topic(), partition.partition(), offset, key, value ?: request.toByteArray())
    }

    // 시험 하나에 쓰는 것들. 저장소가 받은 것(이름표 → 스팬 이름들)과 raw.dlq 로 간 offset 을 적어 둔다
    class Fixture(failWhen: (names: List<String>, attempt: Int) -> Exception? = { _, _ -> null }) {
        val saved = mutableListOf<Pair<String?, List<String>>>()
        val dlq = mutableListOf<Long>()
        val kafka = MockConsumer<String, ByteArray>(OffsetResetStrategy.EARLIEST).apply { assign(listOf(TopicPartition(RawSignal.TRACES.topic, 0))) }
        val registry = SimpleMeterRegistry()
        val counter = RawConsumeCounter(registry)
        val retryMeter = RetryMeter(registry)
        private var attempts = 0
        private val spanStore = SpanStore { rows, token ->
            val names = rows.map { it.spanName }
            failWhen(names, ++attempts)?.let { throw it }
            saved += token to names
        }
        val consumer = RawConsumer(
            counter, spanStore, MetricStore { _, _ -> }, LogStore { _, _ -> }, AgentRegistry { }, ServiceCatalog { emptySet() },
            BatchBoundary(), ConsumerAwareRecordRecoverer { record, _, _ -> dlq += record.offset() },
            retryMeter,
        )
        fun waiting(reason: String) = registry.get(RetryMeter.WAITING_METRIC).tag("topic", RawSignal.TRACES.topic).tag("reason", reason).gauge().value()
        fun attempts(reason: String) = registry.get(RetryMeter.ATTEMPTS_METRIC).tag("topic", RawSignal.TRACES.topic).tag("reason", reason).counter().count()
        fun committed() = kafka.committed(setOf(TopicPartition(RawSignal.TRACES.topic, 0))).values.single()
    }

    Given("정상 레코드 5개") {
        val fixture = Fixture()
        fixture.consumer.onBatch((1000L..1004L).map { record(it) }, fixture.kafka)

        Then("insert 한 번으로 넣고, 이름표는 자리(첫 · 끝 offset)다") {
            fixture.saved shouldContainExactly listOf("raw.traces-0-1000-1004" to (1000L..1004L).map { "span-$it" })
        }
        Then("끝 다음 자리를 커밋하고 메모를 지운다") {
            fixture.committed().offset() shouldBe 1005L
            fixture.committed().metadata() shouldBe ""
        }
        Then("스팬 5건으로 센다") {
            fixture.counter.count(RawSignal.TRACES) shouldBe 5.0
        }
    }

    Given("키가 제각각인 레코드 (#306 : 새 레코드는 키 없음 · 옛 레코드는 신호 이름 · 잘못 붙은 키)") {
        val fixture = Fixture()
        fixture.consumer.onBatch(listOf(record(1000), record(1001, key = "traces"), record(1002, key = "logs")), fixture.kafka)

        Then("키는 보지 않고 토픽(raw.traces)대로 셋 다 스팬으로 넣는다") {
            fixture.saved shouldContainExactly listOf("raw.traces-0-1000-1002" to listOf("span-1000", "span-1001", "span-1002"))
            fixture.dlq shouldBe emptyList()
        }
    }

    Given("가운데에 protobuf 가 아닌 바이트가 낀 묶음") {
        val fixture = Fixture()
        val records = listOf(record(1000), record(1001, value = byteArrayOf(0x0A, 0x7F)), record(1002))
        fixture.consumer.onBatch(records, fixture.kafka)

        Then("나쁜 레코드만 raw.dlq 로 가고 나머지는 한 번에 들어간다") {
            fixture.dlq shouldContainExactly listOf(1001L)
            fixture.saved shouldContainExactly listOf("raw.traces-0-1000-1002" to listOf("span-1000", "span-1002"))
        }
        Then("묶음 전체를 커밋한다 : 나쁜 레코드가 뒤를 막지 않는다") {
            fixture.committed().offset() shouldBe 1003L
        }
    }

    Given("ClickHouse 가 데이터가 틀렸다고 거절하는 레코드가 하나 낀 8개 묶음") {
        // 그 레코드가 들어 있는 insert 는 전부 거절된다 (117 INCORRECT_DATA). 어느 레코드인지는 알려 주지 않는다
        val rejects = { names: List<String>, _: Int -> if ("BAD" in names) ServerException(117, "INCORRECT_DATA", 400, null) else null }
        fun batch() = (1000L..1007L).map { if (it == 1005L) record(it, "BAD") else record(it) }

        When("넣으면") {
            val fixture = Fixture(rejects)
            fixture.consumer.onBatch(batch(), fixture.kafka)

            Then("반씩 나눠 넣어 그 레코드만 raw.dlq 로 간다") {
                fixture.dlq shouldContainExactly listOf(1005L)
                fixture.saved.flatMap { it.second } shouldContainExactly (1000L..1007L).filter { it != 1005L }.map { "span-$it" }
            }
            Then("조각마다 그 조각의 자리로 이름표가 붙는다") {
                fixture.saved.map { it.first } shouldContainExactly listOf("raw.traces-0-1000-1003", "raw.traces-0-1004-1004", "raw.traces-0-1006-1007")
            }
            Then("묶음 전체를 커밋한다") {
                fixture.committed().offset() shouldBe 1008L
            }
        }

        When("같은 묶음을 처음부터 다시 넣으면 (쪼개 넣다가 죽었다 다시 뜬 경우)") {
            val firstRun = Fixture(rejects).also { it.consumer.onBatch(batch(), it.kafka) }
            val secondRun = Fixture(rejects).also { it.consumer.onBatch(batch(), it.kafka) }

            Then("같은 조각 · 같은 이름표가 나온다 : ClickHouse 가 이미 받은 조각을 버릴 수 있다") {
                secondRun.saved shouldBe firstRun.saved
            }
        }
    }

    Given("ClickHouse 에 닿지 못하는 동안 받은 묶음") {
        val fixture = Fixture { _, attempt -> if (attempt == 1) ConnectionInitiationException("Insert request failed", UnknownHostException("clickhouse")) else null }
        val records = (1000L..1004L).map { record(it) }

        When("넣으면") {
            shouldThrow<ConnectionInitiationException> { fixture.consumer.onBatch(records, fixture.kafka) }

            Then("예외를 그대로 올린다 : 쪼개도 똑같이 실패하므로 쪼개지 않는다") {
                fixture.saved shouldBe emptyList()
                fixture.dlq shouldBe emptyList()
            }
            Then("커밋 자리는 그대로이고 끝 메모가 남아 있다") {
                fixture.committed().offset() shouldBe 1000L
                fixture.committed().metadata() shouldBe "end=1004"
            }
        }

        When("에러 핸들러가 같은 레코드로 다시 부르면") {
            fixture.consumer.onBatch(records, fixture.kafka)

            Then("같은 이름표로 들어가고 커밋된다") {
                fixture.saved.map { it.first } shouldContainExactly listOf("raw.traces-0-1000-1004")
                fixture.committed().offset() shouldBe 1005L
            }
        }
    }

    Given("앞 Ingester 가 1000 ~ 1004 를 넣고 커밋 전에 죽었다") {
        val fixture = Fixture()
        BatchBoundary().open(fixture.kafka, partition, 1000, 1004) // 죽은 쪽이 남긴 메모

        When("다시 뜬 Ingester 가 1000 ~ 1009 를 한 번에 받으면") {
            fixture.consumer.onBatch((1000L..1009L).map { record(it) }, fixture.kafka)

            Then("메모대로 잘라 죽기 전과 같은 이름표로 넣는다 : ClickHouse 가 앞 묶음을 버린다") {
                fixture.saved.map { it.first } shouldContainExactly listOf("raw.traces-0-1000-1004", "raw.traces-0-1005-1009")
                fixture.committed().offset() shouldBe 1010L
            }
        }
    }

    Given("메모의 끝보다 적게 받아 들고 있다가, 나머지를 받은 뒤의 insert 가 실패했다") {
        val fixture = Fixture { _, attempt -> if (attempt == 1) ConnectionInitiationException("Insert request failed", UnknownHostException("clickhouse")) else null }
        BatchBoundary().open(fixture.kafka, partition, 1000, 1004) // 죽은 쪽이 남긴 메모
        fixture.consumer.onBatch((1000L..1002L).map { record(it) }, fixture.kafka) // 첫 poll : 들고 있는다
        val secondPoll = (1003L..1009L).map { record(it) }
        shouldThrow<ConnectionInitiationException> { fixture.consumer.onBatch(secondPoll, fixture.kafka) }

        When("에러 핸들러가 둘째 poll 의 레코드만으로 다시 부르면") {
            fixture.consumer.onBatch(secondPoll, fixture.kafka)

            Then("들고 있던 1000 ~ 1002 를 잃지 않고 메모대로 넣는다") {
                fixture.saved shouldContainExactly listOf(
                    "raw.traces-0-1000-1004" to (1000L..1004L).map { "span-$it" },
                    "raw.traces-0-1005-1009" to (1005L..1009L).map { "span-$it" },
                )
                fixture.committed().offset() shouldBe 1010L
            }
        }
    }

    Given("ClickHouse 가 계속 죽어 있다 (#300)") {
        val fixture = Fixture { _, _ -> ConnectionInitiationException("Insert request failed", UnknownHostException("clickhouse")) }
        val records = (1000L..1004L).map { record(it) }
        val start = java.time.Instant.parse("2026-12-02T00:00:00Z")
        fixture.retryMeter.now = { start }
        shouldThrow<ConnectionInitiationException> { fixture.consumer.onBatch(records, fixture.kafka) }

        When("처음 실패한 지 1시간이 지나 다시 불려도 (전에는 10분에 raw.dlq 로 보냈다)") {
            fixture.retryMeter.now = { start.plusSeconds(60 * 60) }

            Then("예외를 올리고 아무것도 보내지 않는다 : 묶음은 Kafka 에 남는다") {
                shouldThrow<ConnectionInitiationException> { fixture.consumer.onBatch(records, fixture.kafka) }
                fixture.dlq shouldBe emptyList()
                fixture.committed().offset() shouldBe 1000L
                fixture.committed().metadata() shouldBe "end=1004"
            }
            Then("얼마나 막혀 있는지 숫자로 보인다 : transient 3600초 · 두 번 실패") {
                fixture.waiting("transient") shouldBe 3600.0
                fixture.waiting("unknown") shouldBe 0.0
                fixture.attempts("transient") shouldBe 2.0
            }
        }
    }

    Given("모르는 실패가 계속 난다 (#300)") {
        val fixture = Fixture { _, _ -> IllegalStateException("처음 보는 실패") }
        val records = (1000L..1004L).map { record(it) }
        val start = java.time.Instant.parse("2026-12-02T00:00:00Z")
        fixture.retryMeter.now = { start }
        shouldThrow<IllegalStateException> { fixture.consumer.onBatch(records, fixture.kafka) }

        When("처음 실패한 지 1시간이 지나 다시 불려도 (전에는 1분에 raw.dlq 로 보냈다)") {
            fixture.retryMeter.now = { start.plusSeconds(60 * 60) }

            Then("일시 장애와 같다 : 예외를 올리고 아무것도 보내지 않는다") {
                shouldThrow<IllegalStateException> { fixture.consumer.onBatch(records, fixture.kafka) }
                fixture.dlq shouldBe emptyList()
                fixture.committed().offset() shouldBe 1000L
            }
            Then("이유는 unknown 으로 구별된다") {
                fixture.waiting("unknown") shouldBe 3600.0
                fixture.waiting("transient") shouldBe 0.0
            }
        }
    }

    Given("한 시간 막혀 있던 묶음 (#300)") {
        var down = true
        val fixture = Fixture { _, _ -> if (down) ConnectionInitiationException("Insert request failed", UnknownHostException("clickhouse")) else null }
        val records = (1000L..1004L).map { record(it) }
        val start = java.time.Instant.parse("2026-12-02T00:00:00Z")
        fixture.retryMeter.now = { start }
        shouldThrow<ConnectionInitiationException> { fixture.consumer.onBatch(records, fixture.kafka) }
        fixture.retryMeter.now = { start.plusSeconds(60 * 60) }

        When("ClickHouse 가 되살아나 다시 불리면") {
            down = false
            fixture.consumer.onBatch(records, fixture.kafka)

            Then("같은 이름표로 들어가고 커밋된다 : raw.dlq 를 거치지 않는다") {
                fixture.saved.map { it.first } shouldContainExactly listOf("raw.traces-0-1000-1004")
                fixture.dlq shouldBe emptyList()
                fixture.committed().offset() shouldBe 1005L
            }
            Then("막힌 시간이 0 으로 돌아온다") {
                fixture.waiting("transient") shouldBe 0.0
            }
        }
    }

    Given("메모대로 자른 앞 묶음은 들어갔고 뒤 묶음이 계속 못 들어간다") {
        // 앞 묶음(1000 ~ 1004)은 들어가고 뒤 묶음은 계속 실패한다
        val fixture = Fixture { names, _ -> if ("span-1005" in names) ConnectionInitiationException("Insert request failed", UnknownHostException("clickhouse")) else null }
        BatchBoundary().open(fixture.kafka, partition, 1000, 1004)
        val records = (1000L..1009L).map { record(it) }
        shouldThrow<ConnectionInitiationException> { fixture.consumer.onBatch(records, fixture.kafka) }

        Then("앞 묶음은 커밋되고 뒤 묶음은 raw.dlq 로 가지 않고 남는다") {
            fixture.saved.map { it.first } shouldContainExactly listOf("raw.traces-0-1000-1004")
            fixture.dlq shouldBe emptyList()
            fixture.committed().offset() shouldBe 1005L
        }
    }

    Given("재시도를 기다리는 사이 파티션을 잃었다 (#300)") {
        val fixture = Fixture { _, _ -> ConnectionInitiationException("Insert request failed", UnknownHostException("clickhouse")) }
        val start = java.time.Instant.parse("2026-12-02T00:00:00Z")
        fixture.retryMeter.now = { start }
        shouldThrow<ConnectionInitiationException> { fixture.consumer.onBatch((1000L..1004L).map { record(it) }, fixture.kafka) }
        fixture.retryMeter.now = { start.plusSeconds(120) }
        fixture.consumer.onPartitionsRevoked(listOf(partition))

        Then("막힌 시간이 0 으로 돌아온다 : 그 묶음은 이제 다른 Ingester 의 일이다") {
            fixture.waiting("transient") shouldBe 0.0
        }
    }

    Given("거절되는 레코드가 절반인 200개 묶음") {
        val rejects = { names: List<String>, _: Int -> if ("BAD" in names) ServerException(117, "INCORRECT_DATA", 400, null) else null }
        val fixture = Fixture(rejects)
        fixture.consumer.onBatch((1000L..1199L).map { if (it % 2 == 0L) record(it, "BAD") else record(it) }, fixture.kafka)

        Then("나쁜 100개만 raw.dlq 로 간다 : 멀쩡한 레코드는 하나도 같이 가지 않는다 (#300. 한도가 50 이던 때는 같이 갔다)") {
            fixture.dlq shouldContainExactly (1000L..1198L step 2).toList()
        }
        Then("멀쩡한 100개는 전부 들어가고, 들어간 조각은 이름표 기억(10,000개) 안쪽이다") {
            fixture.saved.sumOf { it.second.size } shouldBe 100
            fixture.saved.size shouldBe 100
            fixture.committed().offset() shouldBe 1200L
        }
    }

    Given("재시도를 기다리는 사이 파티션이 다른 Ingester 로 넘어갔다") {
        val fixture = Fixture()
        fixture.kafka.assign(emptyList())
        fixture.consumer.onBatch((1000L..1004L).map { record(it) }, fixture.kafka)

        Then("옛 레코드를 넣지 않는다") {
            fixture.saved shouldBe emptyList()
        }
    }
})
