package com.monimo.ingester.inbound.kafka

import org.apache.kafka.common.TopicPartition

// 묶음 insert 에 붙이는 이름표 (#292, ADR #75 3단계). ClickHouse 의 insert_deduplication_token 으로 넘긴다.
//
// 지금까지는 ClickHouse 가 데이터 내용으로 지문을 만들었다 (#187). 레코드 하나 = insert 하나일 때는 그걸로 충분했다.
// 묶음은 다시 읽을 때 경계가 달라지면 내용이 달라져 지문도 달라진다. 그래서 내용이 아니라 **자리**로 이름을 붙인다 :
//   raw.logs-0-1000-1029 = raw.logs 토픽 0번 파티션의 offset 1000 ~ 1029
// 같은 자리를 다시 넣으면 이름표가 같아 ClickHouse 가 버린다. 같은 경계로 자르는 일은 BatchBoundary 가 맡는다.
//
// 레코드 하나만 넣을 때도 같은 모양이다 (first = last).
// 덤 : peer_service 가 재처리 사이에 바뀌어 지문이 달라지던 문제(AGENTS §6)도 자리로 이름을 붙이면 없어진다
object DedupToken {
    fun of(partition: TopicPartition, first: Long, last: Long): String =
        "${partition.topic()}-${partition.partition()}-$first-$last"
}
