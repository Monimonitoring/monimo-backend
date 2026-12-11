package com.monimo.ingester.inbound.kafka

import com.monimo.common.kafka.RawSignal
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import org.apache.kafka.common.TopicPartition
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

// 못 들어가서 다시 넣고 있는 묶음을 숫자로 내놓는다 (#300, ADR #78).
//
// 일시 장애 · 모르는 실패는 raw.dlq 로 보내지 않고 계속 다시 넣는다. 그동안 컨슈머 랙이 쌓여 자기 점검(60초)이 운다.
// 그런데 랙만 봐서는 「넣고는 있는데 느린 것」 인지 「아예 못 넣고 있는 것」 인지 모른다. 고치는 방법이 다르다 :
//   느리다        → 파티션 · Ingester 를 늘린다
//   못 넣고 있다  → ClickHouse 를 살린다 (reason=transient) · 로그를 보고 독성이면 목록에 넣는다 (reason=unknown)
// 이 둘을 가르는 숫자가 여기 있다. **경보는 여기에 걸지 않는다** : 랙과 같이 오르므로 걸면 같은 사건에 두 번 운다
//
//   monimo.ingester.retry.waiting.seconds  게이지  막힌 묶음이 처음 실패한 뒤 지난 초. 안 막혔으면 0
//   monimo.ingester.retry.attempts         카운터  묶음이 못 들어간 횟수 (다시 넣은 것 포함)
//   태그 : topic · reason (transient · unknown). 독성은 기다리지 않으므로 없다
//
// /actuator/metrics/monimo.ingester.retry.waiting.seconds?tag=topic:raw.logs&tag=reason:transient 로 본다
@Component
class RetryMeter(registry: MeterRegistry) {

    // 지금 시각. 시험에서 시간을 돌려 보려고 바꿀 수 있게 뒀다
    @Volatile internal var now: () -> Instant = Instant::now

    // 못 들어가고 있는 묶음. 파티션마다 하나다 (묶음은 순서대로 넣으므로 막힌 것은 늘 하나뿐이다)
    private val waiting = ConcurrentHashMap<TopicPartition, Waiting>()

    private val attempts: Map<Pair<String, FailureClass>, Counter>

    init {
        val keys = RawSignal.entries.flatMap { signal -> REASONS.map { signal.topic to it } }
        keys.forEach { (topic, reason) ->
            Gauge.builder(WAITING_METRIC) { seconds(topic, reason) }
                .description("못 들어가서 다시 넣고 있는 묶음이 처음 실패한 뒤 지난 시간. 안 막혔으면 0")
                .baseUnit("seconds")
                .tag("topic", topic)
                .tag("reason", reason.name.lowercase())
                .register(registry)
        }
        attempts = keys.associateWith { (topic, reason) ->
            Counter.builder(ATTEMPTS_METRIC)
                .description("묶음이 못 들어간 횟수 (reason = transient · unknown)")
                .baseUnit("attempts")
                .tag("topic", topic)
                .tag("reason", reason.name.lowercase())
                .register(registry)
        }
    }

    // 묶음(첫 offset 으로 알아본다)이 못 들어갔다. 이 묶음의 첫 실패면 true 를 돌려준다 (로그를 한 번만 남기려고).
    // 이유가 바뀌어도(끊김 → 디스크 꽉 참) 처음 실패한 시각은 그대로 둔다 : 「얼마나 막혀 있나」 를 재는 숫자다
    fun failed(partition: TopicPartition, first: Long, reason: FailureClass): Boolean {
        var isNew = false
        waiting.compute(partition) { _, old ->
            if (old != null && old.first == first) {
                old.copy(reason = reason)
            } else {
                isNew = true
                Waiting(first, now(), reason)
            }
        }
        attempts[partition.topic() to reason]?.increment()
        return isNew
    }

    // 묶음이 들어갔거나 파티션이 넘어갔다
    fun cleared(partition: TopicPartition) {
        waiting.remove(partition)
    }

    // 그 토픽에서 가장 오래 막혀 있는 파티션의 값
    private fun seconds(topic: String, reason: FailureClass): Double {
        val at = now()
        return waiting.entries
            .filter { it.key.topic() == topic && it.value.reason == reason }
            .maxOfOrNull { Duration.between(it.value.since, at).toMillis() / 1000.0 }
            ?.coerceAtLeast(0.0) ?: 0.0
    }

    private data class Waiting(val first: Long, val since: Instant, val reason: FailureClass)

    companion object {
        const val WAITING_METRIC = "monimo.ingester.retry.waiting.seconds"
        const val ATTEMPTS_METRIC = "monimo.ingester.retry.attempts"
        private val REASONS = listOf(FailureClass.TRANSIENT, FailureClass.UNKNOWN)
    }
}
