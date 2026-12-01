package com.monimo.ingester.inbound.kafka

import java.time.Duration
import java.time.Instant

// 컨슈머 랙 계산 규칙. Kafka 를 부르지 않는 순수 함수라 컨테이너 없이 시험한다 (ConsumerLagTest).
// Kafka 에 묻는 일은 ConsumerLagProbe 가 하고, 여기는 받은 숫자로 랙을 정하기만 한다 (ADR #75).

// 파티션 하나의 세 오프셋.
//   start     : 지금 남아 있는 가장 앞 레코드 자리 (보관 기간이 지나 지워지면 뒤로 간다)
//   end       : 다음에 들어올 레코드 자리 (= 들어온 레코드 수의 끝)
//   committed : 우리 그룹(ingester)이 「여기까지 처리했다」고 남긴 자리. 한 번도 커밋 안 했으면 null
data class PartitionOffsets(val start: Long, val end: Long, val committed: Long?)

// 아직 처리하지 못한 첫 레코드 자리. Ingester 가 다시 뜨면 여기부터 읽는다.
//   커밋이 없으면 auto-offset-reset=earliest 라 맨 앞부터 읽으므로 start
//   커밋이 보관 기간에 지워진 자리보다 앞이면 그 레코드는 이미 없으므로 start (Kafka 도 그렇게 옮긴다)
fun PartitionOffsets.nextToProcess(): Long = maxOf(committed ?: start, start)

// 레코드 수로 본 랙 = 들어온 끝 - 처리할 다음 자리. 음수가 될 수 없다 (커밋이 끝보다 앞서는 일은 없지만 방어)
fun PartitionOffsets.lagRecords(): Long = maxOf(end - nextToProcess(), 0)

// 시간으로 본 랙 = 지금 - 아직 처리 못 한 첫 레코드가 Kafka 에 들어온 시각.
//   랙이 0 이면 밀린 것이 없으니 0
//   첫 레코드 시각을 못 읽었으면(그사이 처리됐거나 지워짐) null : 이번 회차는 모른다
//   시계가 어긋나 음수가 나오면 0 (Collector 와 Ingester 의 시계가 다를 수 있다)
fun lagAge(lagRecords: Long, oldestUnprocessedAt: Instant?, now: Instant): Duration? = when {
    lagRecords == 0L -> Duration.ZERO
    oldestUnprocessedAt == null -> null
    else -> Duration.between(oldestUnprocessedAt, now).takeIf { !it.isNegative } ?: Duration.ZERO
}

// 토픽 하나의 결과. 파티션이 여럿이면 레코드 수는 더하고 시간은 가장 늦은 파티션으로 본다
// (지금은 토픽마다 파티션 1개지만, 늘리는 날 이 규칙이 그대로 맞아야 한다 : ADR #74 되돌림 ②)
data class TopicLag(val records: Long, val age: Duration?)

fun combine(partitions: List<TopicLag>): TopicLag = TopicLag(
    records = partitions.sumOf { it.records },
    age = if (partitions.any { it.age == null && it.records > 0 }) {
        null
    } else {
        partitions.mapNotNull { it.age }.maxOrNull() ?: Duration.ZERO
    },
)
