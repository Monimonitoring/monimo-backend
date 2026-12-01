package com.monimo.ingester.inbound.kafka

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.MockConsumer
import org.apache.kafka.clients.consumer.OffsetAndMetadata
import org.apache.kafka.clients.consumer.OffsetResetStrategy
import org.apache.kafka.common.TopicPartition

// 묶음의 경계를 Kafka 커밋 메타데이터에 적고, 다시 읽을 때 같은 곳에서 자르는지 본다 (#292).
// 컨테이너 없이 돈다 : 자르는 규칙은 순수 함수(plan)이고, 커밋은 Kafka 가 주는 가짜 컨슈머(MockConsumer)로 본다
class BatchBoundaryTest : BehaviorSpec({

    val partition = TopicPartition("raw.logs", 0)
    fun offsets(range: LongRange) = range.toList()
    fun plan(committed: Long?, memoEnd: Long?, waiting: LongRange?, records: LongRange) =
        BatchBoundary.plan(committed, memoEnd, waiting?.let(::offsets).orEmpty(), offsets(records)) { it }

    Given("자르는 규칙") {

        When("메모가 없으면 (평소)") {
            val result = plan(committed = 1000, memoEnd = null, waiting = null, records = 1000L..1029L)
            Then("받은 것 전체가 묶음 하나다") {
                result.batches shouldBe listOf(offsets(1000L..1029L))
                result.carry shouldBe emptyList()
            }
        }

        When("이 그룹이 이 파티션을 처음 읽으면 (커밋 자리 없음)") {
            val result = plan(committed = null, memoEnd = null, waiting = null, records = 0L..9L)
            Then("받은 것 전체가 묶음 하나다") {
                result.batches shouldBe listOf(offsets(0L..9L))
            }
        }

        When("메모가 「끝 1029」 인데 다시 읽으니 1099 까지 왔으면 (넣은 뒤 커밋 전에 죽었다 다시 뜬 경우)") {
            val result = plan(committed = 1000, memoEnd = 1029, waiting = null, records = 1000L..1099L)
            Then("1029 에서 자른다 : 앞 묶음은 처음과 같은 경계라 같은 이름표가 나온다") {
                result.batches shouldBe listOf(offsets(1000L..1029L), offsets(1030L..1099L))
            }
        }

        When("메모의 끝과 받은 것의 끝이 같으면 (스프링이 같은 묶음으로 재시도하는 경우)") {
            val result = plan(committed = 1000, memoEnd = 1029, waiting = null, records = 1000L..1029L)
            Then("그대로 묶음 하나다") {
                result.batches shouldBe listOf(offsets(1000L..1029L))
            }
        }

        When("메모가 「끝 1029」 인데 1010 까지만 왔으면") {
            val result = plan(committed = 1000, memoEnd = 1029, waiting = null, records = 1000L..1010L)
            Then("넣지 않고 들고 있는다 : 지금 넣으면 이름표가 달라진다") {
                result.batches shouldBe emptyList()
                result.carry shouldBe offsets(1000L..1010L)
            }
        }

        When("들고 있던 것 뒤로 나머지가 오면") {
            val result = plan(committed = 1000, memoEnd = 1029, waiting = 1000L..1010L, records = 1011L..1050L)
            Then("이어 붙여 1029 에서 자른다") {
                result.batches shouldBe listOf(offsets(1000L..1029L), offsets(1030L..1050L))
                result.carry shouldBe emptyList()
            }
        }

        When("들고 있던 것과 겹치는 레코드가 다시 오면 (스프링이 poll 전체를 다시 넘겨준 경우)") {
            val result = plan(committed = 1000, memoEnd = 1029, waiting = 1000L..1010L, records = 1005L..1029L)
            Then("겹친 것은 한 번만 쓴다") {
                result.batches shouldBe listOf(offsets(1000L..1029L))
            }
        }

        When("들고 있던 것이 커밋 자리에서 시작하지 않으면 (그사이 다른 쪽이 처리했다)") {
            val result = plan(committed = 1030, memoEnd = null, waiting = 1000L..1010L, records = 1030L..1040L)
            Then("들고 있던 것을 버리고 받은 것만 쓴다") {
                result.batches shouldBe listOf(offsets(1030L..1040L))
            }
        }

        When("받은 것이 전부 메모의 끝 뒤면 (메모가 낡았다)") {
            val result = plan(committed = 1000, memoEnd = 1029, waiting = null, records = 1030L..1040L)
            Then("메모를 무시한다") {
                result.batches shouldBe listOf(offsets(1030L..1040L))
            }
        }

        When("커밋 자리 앞의 레코드가 섞여 오면 (한 poll 에 파티션이 여럿이고 뒤 파티션이 실패해 전체가 다시 온 경우)") {
            val result = plan(committed = 1030, memoEnd = null, waiting = null, records = 1000L..1040L)
            Then("이미 처리한 것은 뺀다") {
                result.batches shouldBe listOf(offsets(1030L..1040L))
            }
        }

        When("받은 것이 전부 커밋 자리 앞이면") {
            val result = plan(committed = 1030, memoEnd = null, waiting = null, records = 1000L..1029L)
            Then("넣을 것이 없다") {
                result.batches shouldBe emptyList()
                result.carry shouldBe emptyList()
            }
        }
    }

    Given("메모 읽기") {
        Then("우리가 적은 모양이면 끝 offset 을 꺼낸다") {
            BatchBoundary.memoEnd(OffsetAndMetadata(1000, "end=1029")) shouldBe 1029L
        }
        Then("메모가 없거나 모르는 모양이면 null 이다") {
            BatchBoundary.memoEnd(OffsetAndMetadata(1000, "")) shouldBe null
            BatchBoundary.memoEnd(OffsetAndMetadata(1000, "something")) shouldBe null
            BatchBoundary.memoEnd(null) shouldBe null
        }
    }

    Given("이름표") {
        Then("토픽 · 파티션 · 첫 offset · 끝 offset 으로 만든다") {
            DedupToken.of(partition, 1000, 1029) shouldBe "raw.logs-0-1000-1029"
        }
    }

    Given("Kafka 에 적고 읽기") {
        fun record(offset: Long) = ConsumerRecord("raw.logs", 0, offset, "logs", ByteArray(0))
        fun consumer() = MockConsumer<String, ByteArray>(OffsetResetStrategy.EARLIEST).apply { assign(listOf(partition)) }

        When("묶음을 열면 (open)") {
            val kafka = consumer()
            val boundary = BatchBoundary()
            boundary.open(kafka, partition, 1000, 1029)

            Then("커밋 자리는 그대로 두고 끝만 메모로 남는다") {
                val committed = kafka.committed(setOf(partition))[partition]!!
                committed.offset() shouldBe 1000L
                committed.metadata() shouldBe "end=1029"
            }
        }

        When("묶음을 닫으면 (close)") {
            val kafka = consumer()
            val boundary = BatchBoundary()
            boundary.open(kafka, partition, 1000, 1029)
            boundary.close(kafka, partition, 1030)

            Then("자리가 끝 다음으로 가고 메모가 지워진다") {
                val committed = kafka.committed(setOf(partition))[partition]!!
                committed.offset() shouldBe 1030L
                committed.metadata() shouldBe ""
            }
        }

        When("열어 둔 채로 죽었다가 새 Ingester 가 더 많은 레코드를 받으면") {
            val kafka = consumer()
            BatchBoundary().open(kafka, partition, 1000, 1004) // 죽기 전 Ingester
            val batches = BatchBoundary().cut(kafka, partition, (1000L..1009L).map(::record)) // 다시 뜬 Ingester : 아는 것이 없다

            Then("Kafka 에서 메모를 읽고 같은 곳에서 자른다") {
                batches.map { batch -> batch.map { it.offset() } } shouldBe listOf(offsets(1000L..1004L), offsets(1005L..1009L))
            }
        }

        When("메모의 끝보다 적게 받았다가 다음 poll 에서 나머지를 받으면") {
            val kafka = consumer()
            BatchBoundary().open(kafka, partition, 1000, 1004)
            val boundary = BatchBoundary()
            val firstCut = boundary.cut(kafka, partition, (1000L..1002L).map(::record))
            val secondCut = boundary.cut(kafka, partition, (1003L..1009L).map(::record))

            Then("첫 번째에는 넣지 않고, 두 번째에 이어 붙여 같은 곳에서 자른다") {
                firstCut shouldBe emptyList()
                secondCut.map { batch -> batch.map { it.offset() } } shouldBe listOf(offsets(1000L..1004L), offsets(1005L..1009L))
            }
        }
    }
})
