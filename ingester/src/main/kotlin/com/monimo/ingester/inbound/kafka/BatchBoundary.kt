package com.monimo.ingester.inbound.kafka

import org.apache.kafka.clients.consumer.CommitFailedException
import org.apache.kafka.clients.consumer.Consumer
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.OffsetAndMetadata
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.errors.RebalanceInProgressException
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.util.concurrent.ConcurrentHashMap

private typealias Raw = ConsumerRecord<String, ByteArray>

// 묶음의 경계를 기억해, 다시 읽어도 같은 곳에서 자르게 한다 (#292, ADR #75 3단계).
//
// 문제 : poll 이 돌려주는 개수는 매번 다르다. 1000 ~ 1029 를 넣고 커밋 전에 죽었다가 다시 뜨면
//        이번에는 1000 ~ 1099 가 올 수 있다. 그대로 넣으면 이름표(DedupToken)가 달라 1000 ~ 1029 가 두 번 들어간다.
//
// 장치 : insert **전에** 「이번 묶음은 1029 까지」 를 Kafka 커밋 메타데이터에 적는다. 커밋 자리는 1000 그대로다.
//   ① open  : 커밋(1000, "end=1029")   자리는 안 움직이고 메모만 남는다
//   ② (RawConsumer 가 insert)
//   ③ close : 커밋(1030, "")           자리가 움직이고 메모가 지워진다
// 다시 뜨면 커밋 자리와 메모를 읽고, 몇 개가 오든 첫 묶음을 1029 에서 자른다 (cut).
//
// Kafka 한 군데에만 적으므로 따로 저장소가 필요 없고, 파티션을 다른 Ingester 가 넘겨받아도 그쪽이 같은 메모를 읽는다
@Component
class BatchBoundary {

    // 우리가 방금 ③ 으로 커밋한 자리. 다음 묶음이 정확히 여기서 시작하면 메모가 없다는 것을 알고 있으므로
    // Kafka 에 다시 묻지 않는다. 그 밖의 모든 경우(처음 · 실패 뒤 · 파티션을 새로 받은 뒤)에는 묻는다
    private val clean = ConcurrentHashMap<TopicPartition, Long>()

    // 메모의 끝까지 아직 다 못 받은 레코드. 다시 뜬 직후 한 번만 쓰인다.
    // poll 이 메모의 끝보다 적게 돌려줄 수 있다 (가져오는 크기 한도 · max.poll.records 를 줄인 경우).
    // 그때 넣어 버리면 이름표가 달라지므로, 끝까지 모일 때까지 들고 있는다.
    // **그 묶음을 닫을 때(close)까지 지우지 않는다** : insert 가 실패하면 스프링이 리스너를 다시 부르는데,
    // 그때 넘어오는 것은 마지막 poll 의 레코드뿐이다. 앞 poll 에서 받아 둔 것은 여기에만 있다
    private val carry = ConcurrentHashMap<TopicPartition, List<Raw>>()

    // 이번에 받은 레코드(한 파티션 · offset 순)를 지금 넣을 묶음들로 자른다.
    // 보통은 받은 것 전체가 묶음 하나다. 빈 목록이면 「아직 넣지 않는다」 는 뜻이다
    fun cut(consumer: Consumer<*, *>, partition: TopicPartition, records: List<Raw>): List<List<Raw>> {
        if (records.isEmpty()) return emptyList()
        if (clean[partition] == records.first().offset()) return listOf(records) // 메모가 없다는 것을 안다

        val committed = consumer.committed(setOf(partition))[partition]
        val waiting = carry[partition].orEmpty()
        val plan = plan(committed?.offset(), memoEnd(committed), waiting, records) { it.offset() }
        if (plan.carry.isNotEmpty()) {
            carry[partition] = plan.carry
            log.info("{} 메모의 끝 {} 까지 아직 못 받았다 (지금 {} 까지). 더 받을 때까지 들고 있는다", partition, memoEnd(committed), plan.carry.last().offset())
        }
        return plan.batches
    }

    // ① 묶음의 끝을 적는다. 자리(first)는 그대로다.
    // 돌려주는 값이 false 면 이 파티션이 더는 우리 것이 아니다 : 넣지 말고 넘어간다
    fun open(consumer: Consumer<*, *>, partition: TopicPartition, first: Long, last: Long): Boolean =
        commit(consumer, partition, OffsetAndMetadata(first, "$MEMO_PREFIX$last"))

    // ③ 다 넣었다. 자리를 끝 다음으로 옮기고 메모를 지운다.
    // false 면 넣기는 했는데 커밋을 못 한 것이다. 파티션을 받은 쪽이 메모를 읽고 같은 묶음을 다시 넣어 ClickHouse 가 버린다
    fun close(consumer: Consumer<*, *>, partition: TopicPartition, next: Long): Boolean {
        val done = commit(consumer, partition, OffsetAndMetadata(next, ""))
        if (done) {
            clean[partition] = next
            carry.remove(partition) // 들고 있던 것은 방금 닫은 묶음에 다 들어갔다
        }
        return done
    }

    // insert 가 실패했다. 다음에 Kafka 에 커밋 자리와 메모를 다시 묻는다. 들고 있던 레코드는 그대로 둔다
    fun forget(partitions: Collection<TopicPartition>) {
        partitions.forEach { clean.remove(it) }
    }

    // 파티션을 새로 받았거나 잃었다. 들고 있던 레코드까지 버린다 : 그사이 다른 Ingester 가 처리했을 수 있다
    fun reset(partitions: Collection<TopicPartition>) {
        partitions.forEach { clean.remove(it); carry.remove(it) }
    }

    // 리밸런스로 파티션을 잃은 뒤의 커밋은 실패한다. 예외로 올리면 에러 핸들러가 이 묶음을 재시도하다 raw.dlq 로 보내는데,
    // 그 묶음은 파티션을 받은 쪽이 이미 처리한다. 그래서 여기서 삼키고 「우리 것이 아니다」 로 알린다
    private fun commit(consumer: Consumer<*, *>, partition: TopicPartition, offset: OffsetAndMetadata): Boolean =
        try {
            consumer.commitSync(mapOf(partition to offset))
            true
        } catch (e: CommitFailedException) {
            lost(partition, e)
        } catch (e: RebalanceInProgressException) {
            lost(partition, e)
        }

    private fun lost(partition: TopicPartition, e: Exception): Boolean {
        reset(listOf(partition))
        log.warn("{} 커밋을 못 했다 (파티션이 넘어갔다). 이 묶음은 받은 쪽이 처리한다 : {}", partition, e.message)
        return false
    }

    data class Plan<T>(val batches: List<List<T>>, val carry: List<T>)

    companion object {
        private const val MEMO_PREFIX = "end="
        private val log = LoggerFactory.getLogger(BatchBoundary::class.java)

        // 메모에서 끝 offset 을 꺼낸다. 메모가 없거나 우리 모양이 아니면 null
        fun memoEnd(committed: OffsetAndMetadata?): Long? =
            committed?.metadata()?.takeIf { it.startsWith(MEMO_PREFIX) }?.removePrefix(MEMO_PREFIX)?.toLongOrNull()

        // 자르는 규칙. Kafka 없이 시험하려고 밖으로 꺼냈다 (BatchBoundaryTest).
        //   committed : 커밋 자리 (없으면 null = 이 그룹이 이 파티션을 처음 읽는다)
        //   memoEnd   : 메모의 끝 (없으면 null)
        //   waiting   : 앞서 들고 있던 것
        //   records   : 이번에 받은 것
        fun <T> plan(committed: Long?, memoEnd: Long?, waiting: List<T>, records: List<T>, offsetOf: (T) -> Long): Plan<T> {
            // 커밋 자리 앞의 것은 이미 처리한 것이다. 한 poll 에 파티션이 여럿일 때 뒤 파티션이 실패하면
            // 스프링이 poll 전체를 다시 넘겨주므로, 앞 파티션의 것이 다시 온다
            val fresh = if (committed == null) records else records.filter { offsetOf(it) >= committed }

            // 들고 있던 것은 커밋 자리에서 시작하고 이번 것과 이어질 때만 쓴다. 아니면 그사이 무슨 일이 있었던 것이라 버린다
            val usable = waiting.isNotEmpty() && committed != null && offsetOf(waiting.first()) == committed &&
                fresh.isNotEmpty() && offsetOf(fresh.first()) <= offsetOf(waiting.last()) + 1
            val all = if (usable) waiting + fresh.filter { offsetOf(it) > offsetOf(waiting.last()) } else fresh
            if (all.isEmpty()) return Plan(emptyList(), emptyList())

            // 메모가 없거나, 받은 것이 전부 메모의 끝 뒤라면(메모가 낡았다) 받은 것 전체가 묶음 하나다
            if (memoEnd == null || offsetOf(all.first()) > memoEnd) return Plan(listOf(all), emptyList())

            // 메모의 끝까지 못 받았으면 기다린다
            if (offsetOf(all.last()) < memoEnd) return Plan(emptyList(), all)

            // 메모의 끝에서 자른다. 뒤에 남은 것은 새 묶음이다
            val head = all.filter { offsetOf(it) <= memoEnd }
            val tail = all.filter { offsetOf(it) > memoEnd }
            return Plan(listOfNotNull(head, tail.takeIf { it.isNotEmpty() }), emptyList())
        }
    }
}
