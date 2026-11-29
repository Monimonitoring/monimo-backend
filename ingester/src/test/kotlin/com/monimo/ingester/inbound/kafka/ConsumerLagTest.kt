package com.monimo.ingester.inbound.kafka

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import java.time.Duration
import java.time.Instant

// 랙 계산 규칙만 본다 (Kafka 없이). Kafka 에 실제로 묻는 쪽은 ConsumerLagProbeTest 가 본다
class ConsumerLagTest : BehaviorSpec({

    val now = Instant.parse("2026-11-28T03:00:00Z")

    Given("끝 오프셋 1,000 · 커밋 990 · 맨 앞 0") {
        val offsets = PartitionOffsets(start = 0, end = 1_000, committed = 990)

        When("랙을 구하면") {
            Then("다음에 처리할 자리는 990, 레코드 랙은 10") {
                offsets.nextToProcess() shouldBe 990
                offsets.lagRecords() shouldBe 10
            }
        }
    }

    Given("한 번도 커밋하지 않은 그룹 (맨 앞 100 · 끝 130)") {
        val offsets = PartitionOffsets(start = 100, end = 130, committed = null)

        When("랙을 구하면") {
            Then("auto-offset-reset=earliest 처럼 맨 앞부터 친다 : 랙 30") {
                offsets.nextToProcess() shouldBe 100
                offsets.lagRecords() shouldBe 30
            }
        }
    }

    Given("커밋 자리가 보관 기간에 지워진 앞쪽이다 (커밋 50 · 맨 앞 200 · 끝 260)") {
        val offsets = PartitionOffsets(start = 200, end = 260, committed = 50)

        When("랙을 구하면") {
            Then("이미 없는 레코드는 세지 않는다 : 맨 앞(200)부터 랙 60") {
                offsets.nextToProcess() shouldBe 200
                offsets.lagRecords() shouldBe 60
            }
        }
    }

    Given("다 따라잡았다 (커밋 = 끝)") {
        val offsets = PartitionOffsets(start = 0, end = 500, committed = 500)

        When("시간 랙을 구하면") {
            Then("레코드 랙 0 · 시간 랙 0 : 첫 레코드 시각을 몰라도 된다") {
                offsets.lagRecords() shouldBe 0
                lagAge(offsets.lagRecords(), null, now) shouldBe Duration.ZERO
            }
        }
    }

    Given("밀린 첫 레코드가 95초 전에 Kafka 에 들어왔다") {
        When("시간 랙을 구하면") {
            Then("95초") {
                lagAge(3, now.minusSeconds(95), now) shouldBe Duration.ofSeconds(95)
            }
        }

        When("첫 레코드를 못 읽었으면 (그사이 처리됐거나 지워짐)") {
            Then("모름(null) : 0 으로 치지 않는다") {
                lagAge(3, null, now) shouldBe null
            }
        }

        When("Collector 시계가 앞서 첫 레코드 시각이 지금보다 뒤면") {
            Then("음수가 아니라 0") {
                lagAge(3, now.plusSeconds(4), now) shouldBe Duration.ZERO
            }
        }
    }

    Given("파티션이 둘인 토픽 (파티션을 늘리는 날을 위해)") {
        When("하나는 10건 · 30초, 하나는 5건 · 70초 밀렸으면") {
            Then("레코드는 더하고(15) 시간은 가장 늦은 쪽(70초)") {
                combine(listOf(TopicLag(10, Duration.ofSeconds(30)), TopicLag(5, Duration.ofSeconds(70)))) shouldBe
                    TopicLag(15, Duration.ofSeconds(70))
            }
        }

        When("밀린 파티션 하나의 시각을 몰랐으면") {
            Then("토픽 시간도 모름(null) : 아는 쪽만 보고 작게 말하지 않는다") {
                combine(listOf(TopicLag(10, Duration.ofSeconds(30)), TopicLag(5, null))).age shouldBe null
            }
        }

        When("밀리지 않은 파티션만 시각이 없으면") {
            Then("상관없다 : 30초") {
                combine(listOf(TopicLag(10, Duration.ofSeconds(30)), TopicLag(0, null))).age shouldBe Duration.ofSeconds(30)
            }
        }
    }
})
