package com.monimo.ingester.inbound.kafka

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.apache.kafka.common.TopicPartition
import java.time.Instant

// 못 들어간 묶음을 숫자로 내놓는 규칙만 본다 (#300). RawConsumer 가 언제 부르는지는 RawConsumerBatchTest 가 본다
class RetryMeterTest : BehaviorSpec({

    val start = Instant.parse("2026-12-11T00:00:00Z")
    val registry = SimpleMeterRegistry()
    val meter = RetryMeter(registry).apply { now = { start } }
    fun waiting(topic: String, reason: String) = registry.get(RetryMeter.WAITING_METRIC).tag("topic", topic).tag("reason", reason).gauge().value()
    fun attempts(topic: String, reason: String) = registry.get(RetryMeter.ATTEMPTS_METRIC).tag("topic", topic).tag("reason", reason).counter().count()

    Given("아무것도 막히지 않았다") {
        Then("토픽 셋 · 이유 둘이 전부 0 으로 보인다 : 지표가 없는 것과 0 은 다르다") {
            listOf("raw.traces", "raw.metrics", "raw.logs").forEach { topic ->
                waiting(topic, "transient") shouldBe 0.0
                waiting(topic, "unknown") shouldBe 0.0
            }
        }
    }

    Given("raw.logs 의 파티션 둘이 서로 다른 때에 막혔다") {
        val first = meter.failed(TopicPartition("raw.logs", 0), 100, FailureClass.TRANSIENT)
        meter.now = { start.plusSeconds(40) }
        meter.failed(TopicPartition("raw.logs", 1), 700, FailureClass.TRANSIENT)
        meter.now = { start.plusSeconds(100) }

        Then("그 묶음의 첫 실패라고 알려 준다") { first shouldBe true }
        Then("가장 오래 막힌 파티션의 값을 낸다") { waiting("raw.logs", "transient") shouldBe 100.0 }
        Then("다른 토픽은 0 이다") { waiting("raw.traces", "transient") shouldBe 0.0 }

        When("같은 묶음이 다른 이유로 또 실패하면 (끊김 → 모르는 실패)") {
            val again = meter.failed(TopicPartition("raw.logs", 0), 100, FailureClass.UNKNOWN)

            Then("첫 실패가 아니다") { again shouldBe false }
            Then("처음 실패한 시각은 그대로이고 이유만 옮겨 간다") {
                waiting("raw.logs", "unknown") shouldBe 100.0
                waiting("raw.logs", "transient") shouldBe 60.0 // 남은 파티션 1
            }
            Then("횟수는 이유마다 따로 센다") {
                attempts("raw.logs", "transient") shouldBe 2.0
                attempts("raw.logs", "unknown") shouldBe 1.0
            }
        }

        When("그 파티션에서 다음 묶음이 막히면 (앞 묶음은 들어갔다)") {
            meter.cleared(TopicPartition("raw.logs", 0))
            val next = meter.failed(TopicPartition("raw.logs", 0), 105, FailureClass.TRANSIENT)

            Then("새 묶음이라 처음부터 다시 잰다") {
                next shouldBe true
                meter.now = { start.plusSeconds(130) }
                waiting("raw.logs", "transient") shouldBe 90.0 // 파티션 1 이 40초에 막혀 90초째, 파티션 0 은 30초째
            }
        }

        When("둘 다 풀리면") {
            meter.cleared(TopicPartition("raw.logs", 0))
            meter.cleared(TopicPartition("raw.logs", 1))

            Then("0 으로 돌아온다") {
                waiting("raw.logs", "transient") shouldBe 0.0
                waiting("raw.logs", "unknown") shouldBe 0.0
            }
        }
    }
})
