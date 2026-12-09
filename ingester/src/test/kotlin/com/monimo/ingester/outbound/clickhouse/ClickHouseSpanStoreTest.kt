package com.monimo.ingester.outbound.clickhouse

import com.clickhouse.client.api.Client
import com.monimo.ingester.support.TestInfraConfig
import com.monimo.ingester.transform.SpanEvent
import com.monimo.ingester.transform.SpanRow
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import java.time.Instant

// 진짜 ClickHouse 에 넣고 다시 읽어 확인한다. 표는 TestInfraConfig 가 db/clickhouse DDL 로 만들어 둔다.
// 변환 규칙은 SpanTranslatorTest 가 보고, 여기서는 "우리 모델이 표에 제대로 들어가는가" 만 본다
@SpringBootTest
@Import(TestInfraConfig::class)
class ClickHouseSpanStoreTest(
    store: ClickHouseSpanStore,
    client: Client,
) : BehaviorSpec({

    fun rowOf(traceId: String, attributes: Map<String, String> = emptyMap(), events: List<SpanEvent> = emptyList()) = SpanRow(
        traceId = traceId,
        spanId = "0123456789abcdef",
        parentSpanId = "",
        startTime = Instant.parse("2026-09-30T01:02:03.123456789Z"),
        durationNs = 800_000_000L,
        serviceName = "shop-order",
        agentId = "shop-order-7c9d5f-2xk8p",
        spanName = "POST /orders",
        spanKind = "SERVER",
        statusCode = "ERROR",
        httpStatus = 500,
        peerAddress = "",
        peerService = "",
        attributes = attributes,
        events = events,
    )

    // 넣은 것이 보일 때까지 잠깐 기다린다. ClickHouse 는 넣은 직후 조회에 약간 시차가 있을 수 있다
    fun countWhere(condition: String): Long {
        repeat(20) {
            val value = client.queryAll("SELECT count() FROM monimo.spans WHERE $condition").first().getLong(1)
            if (value > 0) return value
            Thread.sleep(200)
        }
        return client.queryAll("SELECT count() FROM monimo.spans WHERE $condition").first().getLong(1)
    }

    Given("스팬 한 줄") {
        val traceId = "a".repeat(32)

        When("저장하면") {
            store.save(listOf(rowOf(traceId)), null)

            Then("표에서 다시 찾을 수 있다") {
                countWhere("trace_id = '$traceId'") shouldBe 1L
            }

            Then("값이 그대로 들어간다") {
                val row = client.queryAll(
                    "SELECT service_name, agent_id, span_kind, status_code, http_status, duration_ns, " +
                        "toString(start_time) FROM monimo.spans WHERE trace_id = '$traceId'",
                ).first()
                row.getString(1) shouldBe "shop-order"
                row.getString(2) shouldBe "shop-order-7c9d5f-2xk8p"
                row.getString(3) shouldBe "SERVER"
                row.getString(4) shouldBe "ERROR"
                row.getInteger(5) shouldBe 500
                row.getLong(6) shouldBe 800_000_000L
                // 나노초까지 보존되는지 (DateTime64(9))
                row.getString(7) shouldBe "2026-09-30 01:02:03.123456789"
            }
        }
    }

    Given("카나리 표식이 붙은 스팬") {
        val traceId = "b".repeat(32)

        When("저장하면") {
            store.save(listOf(rowOf(traceId, mapOf(SpanRow.CANARY_KEY to "true"))), null)

            Then("Watchdog 이 쓸 조회(mapContains)로 찾힌다") {
                countWhere("mapContains(attributes, '${SpanRow.CANARY_KEY}') AND trace_id = '$traceId'") shouldBe 1L
            }
        }
    }

    Given("여러 줄") {
        val traceId = "c".repeat(32)

        When("한 번에 저장하면") {
            store.save((1..50).map { rowOf(traceId) }, null)

            Then("50줄이 다 들어간다") {
                countWhere("trace_id = '$traceId'") shouldBe 50L
            }
        }

        When("빈 목록을 저장하면") {
            store.save(emptyList(), null)

            Then("아무 일도 일어나지 않는다") {
                countWhere("trace_id = '$traceId'") shouldBe 50L
            }
        }
    }

    Given("따옴표와 줄바꿈이 든 Attribute") {
        val traceId = "d".repeat(32)

        When("저장하면") {
            store.save(listOf(rowOf(traceId, mapOf("db.statement" to "SELECT \"x\"\nFROM t WHERE a = 'b'"))), null)

            Then("한 줄 JSON 이 깨지지 않고 값이 그대로 남는다") {
                val value = client.queryAll(
                    "SELECT attributes['db.statement'] FROM monimo.spans WHERE trace_id = '$traceId'",
                ).first().getString(1)
                value shouldBe "SELECT \"x\"\nFROM t WHERE a = 'b'"
            }
        }
    }

    Given("예외 사건 두 개가 든 스팬") {
        val traceId = "e".repeat(32)
        val at = Instant.parse("2026-10-02T01:02:03.123456789Z")
        val events = listOf(
            SpanEvent(at, "exception", mapOf("exception.type" to "TimeoutException", "exception.message" to "카드사 응답 없음")),
            SpanEvent(at.plusMillis(700), "exception", mapOf("exception.type" to "SQLException", "exception.stacktrace" to "SQLException\n\tat Repo.save(Repo.kt:10)")),
        )

        When("저장하면") {
            store.save(listOf(rowOf(traceId, events = events)), null)

            Then("Nested 세 배열이 같은 길이 2 로 들어간다") {
                countWhere("trace_id = '$traceId'") shouldBe 1L
                val row = client.queryAll(
                    "SELECT length(events.ts), length(events.name), length(events.attributes) FROM monimo.spans WHERE trace_id = '$traceId'",
                ).first()
                row.getLong(1) shouldBe 2L
                row.getLong(2) shouldBe 2L
                row.getLong(3) shouldBe 2L
            }

            Then("같은 인덱스끼리 한 사건이다 — 첫 사건의 종류 · 둘째 사건의 스택트레이스 · 시각이 나노초까지") {
                val row = client.queryAll(
                    "SELECT events.name[1], events.attributes[1]['exception.type'], events.attributes[2]['exception.stacktrace'], toString(events.ts[1]) " +
                        "FROM monimo.spans WHERE trace_id = '$traceId'",
                ).first()
                row.getString(1) shouldBe "exception"
                row.getString(2) shouldBe "TimeoutException"
                row.getString(3) shouldBe "SQLException\n\tat Repo.save(Repo.kt:10)"
                row.getString(4) shouldBe "2026-10-02 01:02:03.123456789"
            }

            Then("예외가 있는 스팬만 고를 수 있다 — 조회(/errors)가 쓰는 방식") {
                client.queryAll("SELECT count() FROM monimo.spans WHERE trace_id = '$traceId' AND has(events.name, 'exception')")
                    .first().getLong(1) shouldBe 1L
            }
        }
    }

    Given("Kafka 에 넣은 시각(published_at)이 붙은 스팬 (ADR #75)") {
        val traceId = "1".repeat(32)
        val publishedAt = Instant.parse("2026-09-30T01:02:04.567Z")

        When("저장하면") {
            store.save(listOf(rowOf(traceId).copy(publishedAt = publishedAt)), null)

            Then("밀리초까지 그대로 들어간다") {
                countWhere("trace_id = '$traceId'") shouldBe 1L
                client.queryAll("SELECT toString(published_at) FROM monimo.spans WHERE trace_id = '$traceId'")
                    .first().getString(1) shouldBe "2026-09-30 01:02:04.567"
            }
        }

        When("커밋 전에 죽어 같은 레코드가 다시 들어오면 (시각도 레코드에 붙은 같은 값)") {
            store.save(listOf(rowOf(traceId).copy(publishedAt = publishedAt)), null)

            Then("insert 중복 제거가 그대로 걸러 1줄이다 : 시각이 지문을 바꾸지 않는다") {
                Thread.sleep(500)
                countWhere("trace_id = '$traceId'") shouldBe 1L
            }
        }

        When("시각만 다른 같은 스팬을 넣으면 (insert 할 때 now64 를 찍었다면 다시 넣을 때마다 이렇게 된다)") {
            store.save(listOf(rowOf(traceId).copy(publishedAt = publishedAt.plusMillis(1))), null)

            Then("지문이 달라 중복 제거가 못 거른다 : 2줄. 그래서 insert 시각이 아니라 Kafka 레코드 시각을 쓴다") {
                val deadline = System.currentTimeMillis() + 4_000
                while (System.currentTimeMillis() < deadline && countWhere("trace_id = '$traceId'") < 2L) Thread.sleep(200)
                countWhere("trace_id = '$traceId'") shouldBe 2L
            }
        }
    }

    // 묶음 insert 의 중복 제거 (#292). 이름표를 주면 ClickHouse 가 내용이 아니라 이름표로 가린다
    Given("이름표(dedupToken)를 붙여 넣은 묶음") {
        val first = "3".repeat(32)
        val second = "4".repeat(32)
        val third = "5".repeat(32)
        store.save(listOf(rowOf(first), rowOf(second)), "raw.traces-0-1000-1001")

        When("같은 이름표로 같은 묶음을 다시 넣으면 (넣은 뒤 커밋 전에 죽었다 다시 뜬 경우)") {
            store.save(listOf(rowOf(first), rowOf(second)), "raw.traces-0-1000-1001")

            Then("두 번째는 버려진다 : 각 1줄") {
                Thread.sleep(500)
                countWhere("trace_id = '$first'") shouldBe 1L
                countWhere("trace_id = '$second'") shouldBe 1L
            }
        }

        When("같은 이름표인데 내용이 다르면 (재처리 사이에 peer_service 가 바뀐 경우가 이렇다)") {
            store.save(listOf(rowOf(first).copy(peerService = "shop-payment"), rowOf(second)), "raw.traces-0-1000-1001")

            Then("그래도 버려진다 : 내용이 아니라 이름표로 가린다") {
                Thread.sleep(500)
                countWhere("trace_id = '$first'") shouldBe 1L
            }
        }

        When("다른 이름표로 넣으면 (다음 묶음)") {
            store.save(listOf(rowOf(third)), "raw.traces-0-1002-1002")

            Then("들어간다") {
                countWhere("trace_id = '$third'") shouldBe 1L
            }
        }

        When("같은 내용을 다른 이름표로 넣으면 (경계가 달라진 경우. BatchBoundary 가 막으려는 것이 이것이다)") {
            store.save(listOf(rowOf(third)), "raw.traces-0-1002-1005")

            Then("못 거른다 : 2줄") {
                val deadline = System.currentTimeMillis() + 4_000
                while (System.currentTimeMillis() < deadline && countWhere("trace_id = '$third'") < 2L) Thread.sleep(200)
                countWhere("trace_id = '$third'") shouldBe 2L
            }
        }
    }

    Given("이름표를 붙여 넣은 묶음 뒤로 다른 묶음 150개가 들어온 상태 (#298)") {
        val target = "6".repeat(32)
        store.save(listOf(rowOf(target)), "raw.traces-0-2000-2000")
        repeat(150) { i -> store.save(listOf(rowOf("7".repeat(28) + "%04d".format(i))), "raw.traces-0-${2001 + i}-${2001 + i}") }

        When("맨 처음 묶음을 같은 이름표로 다시 넣으면 (긴 장애 뒤 재처리)") {
            store.save(listOf(rowOf(target)), "raw.traces-0-2000-2000")

            Then("그래도 버려진다 : 1줄. 기억이 100 묶음이면 밀려나 2줄이 된다") {
                Thread.sleep(500)
                countWhere("trace_id = '$target'") shouldBe 1L
            }
        }
    }

    Given("Kafka 시각을 모르는 스팬") {
        val traceId = "2".repeat(32)

        When("저장하면") {
            store.save(listOf(rowOf(traceId)), null)

            Then("published_at 은 1970 (= 모름)이다") {
                countWhere("trace_id = '$traceId'") shouldBe 1L
                client.queryAll("SELECT toUnixTimestamp64Milli(published_at) FROM monimo.spans WHERE trace_id = '$traceId'")
                    .first().getLong(1) shouldBe 0L
            }
        }
    }

    Given("사건이 없는 스팬") {
        val traceId = "f".repeat(32)

        When("저장하면") {
            store.save(listOf(rowOf(traceId)), null)

            Then("events 는 빈 배열이고 예외 필터에 걸리지 않는다") {
                countWhere("trace_id = '$traceId'") shouldBe 1L
                client.queryAll("SELECT length(events.name) FROM monimo.spans WHERE trace_id = '$traceId'").first().getLong(1) shouldBe 0L
                client.queryAll("SELECT count() FROM monimo.spans WHERE trace_id = '$traceId' AND has(events.name, 'exception')").first().getLong(1) shouldBe 0L
            }
        }
    }
})
