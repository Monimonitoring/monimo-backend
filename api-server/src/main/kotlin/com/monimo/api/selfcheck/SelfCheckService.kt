package com.monimo.api.selfcheck

import com.monimo.api.selfcheck.dto.AgeCheck
import com.monimo.api.selfcheck.dto.IngesterLagCheck
import com.monimo.api.selfcheck.dto.OutboxCheck
import com.monimo.api.selfcheck.dto.PostgresCheck
import com.monimo.api.selfcheck.dto.SelfCheckResponse
import com.monimo.common.kafka.RawTopics
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.sql.DataSource

// PG 두드림 + Detector · Collector · Notifier 낡음 게이지 + 발송 큐 적체 + Ingester 컨슈머 랙. Watchdog 이 밖에서
// "PG 가 죽었다 · Detector 가 멈췄다 · Slack 으로 안 나간다 · 적재가 밀린다" 를 볼 유일한 문 (#226 · #267, #208 ⑥, ADR #75)
@Service
class SelfCheckService(
    dataSource: DataSource,
    private val gauges: GaugeReader,
    private val props: SelfCheckProperties,
) {
    private val jdbc = JdbcTemplate(dataSource)

    // PG 가 죽으면 연결을 얻는 데 Hikari connectionTimeout(30초)까지 걸린다. Watchdog 이 그만큼 기다리게 하지 않으려고
    // 다른 스레드에서 두드리고 기한만큼만 기다린다. 기한을 넘긴 스레드는 Hikari 가 포기할 때 알아서 끝난다
    private val executor = Executors.newCachedThreadPool { r -> Thread(r, "self-check").apply { isDaemon = true } }

    // 여섯을 동시에 : 차례로 하면 PG 기한 + 게이지 기한이 더해져 Watchdog 의 호출 기한(10초)을 넘긴다
    fun check(): SelfCheckResponse {
        val detector = CompletableFuture.supplyAsync({ age(props.detectorManagementUrl, DETECTOR_GAUGE, props.detectorMaxAge) }, executor)
        val collector = CompletableFuture.supplyAsync({ age(props.collectorManagementUrl, COLLECTOR_GAUGE, props.collectorMaxAge) }, executor)
        val notifier = CompletableFuture.supplyAsync({ age(props.notifierManagementUrl, NOTIFIER_GAUGE, props.notifierMaxAge) }, executor)
        val outbox = CompletableFuture.supplyAsync({ outbox() }, executor)
        val ingester = CompletableFuture.supplyAsync({ ingesterLag() }, executor)
        return SelfCheckResponse(
            postgres = pingPostgres(),
            detector = detector.join(),
            collector = collector.join(),
            notifier = notifier.join(),
            outbox = outbox.join(),
            ingester = ingester.join(),
        )
    }

    private fun pingPostgres(): PostgresCheck {
        val started = System.nanoTime()
        val elapsed = { (System.nanoTime() - started) / 1_000_000 }
        val future = CompletableFuture.supplyAsync({ jdbc.queryForObject("SELECT 1", Int::class.java) }, executor)
        return try {
            future.get(props.postgresTimeout.toMillis(), TimeUnit.MILLISECONDS)
            PostgresCheck(ok = true, ms = elapsed())
        } catch (e: TimeoutException) {
            PostgresCheck(ok = false, ms = elapsed(), error = "timeout")
        } catch (e: ExecutionException) {
            PostgresCheck(ok = false, ms = elapsed(), error = (e.cause ?: e).javaClass.simpleName)
        }
    }

    // 발송 큐를 직접 본다 : Notifier 가 돌아도 Slack 이 안 받으면 줄이 PENDING 에 남아 재시도되다 FAILED 가 된다.
    // 게이지(큐 읽기 성공)로는 이것을 못 잡는다. 표 주인은 알림 파트, 여기서는 읽기만 한다 (#267)
    private fun outbox(): OutboxCheck {
        val max = props.outboxMaxPending.seconds
        val future = CompletableFuture.supplyAsync({
            jdbc.queryForMap(
                """
                SELECT (SELECT EXTRACT(EPOCH FROM (now() - MIN(created_at)))::bigint
                          FROM notification_outbox WHERE status IN ('PENDING', 'IN_FLIGHT')) AS oldest_pending_sec,
                       (SELECT COUNT(*) FROM notification_outbox
                         WHERE status = 'FAILED' AND updated_at >= now() - make_interval(secs => ?)) AS failed_recent
                """.trimIndent(),
                props.outboxFailedWindow.seconds.toDouble(),
            )
        }, executor)
        return try {
            val row = future.get(props.postgresTimeout.toMillis(), TimeUnit.MILLISECONDS)
            val oldest = (row["oldest_pending_sec"] as Number?)?.toLong()
            val failed = (row["failed_recent"] as Number).toLong()
            // FAILED 도 ok=false : 웹훅이 틀리면 줄이 75초 안에 재시도 한도에 닿아 FAILED 가 되므로 PENDING 나이만 보면 180초를 못 넘기고 놓친다 (로컬 실측)
            OutboxCheck(ok = (oldest ?: 0) <= max && failed == 0L, oldestPendingSec = oldest, failedRecent = failed, maxSec = max)
        } catch (e: TimeoutException) {
            OutboxCheck(ok = false, oldestPendingSec = null, failedRecent = 0, maxSec = max, error = "timeout")
        } catch (e: ExecutionException) {
            OutboxCheck(ok = false, oldestPendingSec = null, failedRecent = 0, maxSec = max, error = (e.cause ?: e).javaClass.simpleName)
        }
    }

    private fun age(managementUrl: String, gauge: String, max: Duration): AgeCheck {
        val value = gauges.read(managementUrl, gauge)
            ?: return AgeCheck(ok = false, ageSec = null, maxSec = max.seconds, error = "unreachable")
        return AgeCheck(ok = value <= max.seconds, ageSec = value, maxSec = max.seconds)
    }

    // 컨슈머 랙 (ADR #75). 판정은 여기서 한다 : Ingester 는 숫자만 내놓는다 (ADR #54 와 같은 나눔).
    // 낡음을 먼저 본다 : Ingester 가 Kafka 에 못 묻고 있으면 랙 숫자는 마지막으로 잰 값에 멈춰 있어 0 이어도 믿을 수 없다.
    // 읽기는 세 번에 끝난다 : refresh.age → 토픽 셋의 age(동시에) → 가장 늦은 토픽의 records. 각각 게이지 기한(2초)이라
    // Ingester 가 느리게라도 답하면 최대 6초, 죽었으면 첫 읽기에서 끝난다. Watchdog 의 호출 기한(10초) 안이다
    //
    // 왜 밀렸는지를 같이 싣는다 (#302, ADR #79). 랙만으로는 「넣고는 있는데 느린 것」 과 「못 넣고 다시 넣는 중」 을 못 가른다.
    // Ingester 가 #300 으로 내놓는 재시도 게이지(토픽 셋 × 이유 둘)를 토픽 age 와 **같이** 읽어 시간이 더 들지 않게 한다.
    // 이 칸은 판정에 쓰지 않는다 : ok 는 랙으로만 정한다. 못 읽어도(옛 Ingester 에는 이 게이지가 없다) 칸만 비운다.
    // 랙을 못 읽어 unreachable 로 먼저 나가면 띄워 둔 여섯 읽기는 버려진다 : 게이지 기한(2초) 안에 스스로 끝난다
    private fun ingesterLag(): IngesterLagCheck {
        val url = props.ingesterManagementUrl
        val max = props.ingesterMaxLagAge.seconds
        val refreshMax = props.ingesterMaxRefreshAge.seconds
        val unreachable = IngesterLagCheck(ok = false, ageSec = null, maxSec = max, refreshMaxSec = refreshMax, error = "unreachable")

        val refresh = gauges.read(url, INGESTER_LAG_REFRESH_GAUGE) ?: return unreachable
        val ageReads = RawTopics.ALL
            .associateWith { CompletableFuture.supplyAsync({ gauges.read(url, "$INGESTER_LAG_AGE_GAUGE?tag=topic:$it") }, executor) }
        val retries = RETRY_REASONS.flatMap { reason -> RawTopics.ALL.map { topic -> reason to topic } }
            .map { (reason, topic) ->
                reason to CompletableFuture.supplyAsync({ gauges.read(url, "$INGESTER_RETRY_WAITING_GAUGE?tag=topic:$topic&tag=reason:$reason") }, executor)
            }
        val ages = ageReads.mapValues { (_, read) -> read.join() ?: return unreachable }
        val (topic, age) = ages.maxBy { it.value }
        val records = gauges.read(url, "$INGESTER_LAG_RECORDS_GAUGE?tag=topic:$topic")
        val stale = refresh > refreshMax
        // 여섯 중 하나라도 못 읽었으면 「모름」 이다 (0 으로 치지 않는다). 다 읽었으면 가장 오래 막힌 것 하나를 싣는다
        val waiting = retries.map { (reason, read) -> reason to (read.join() ?: Double.NaN) }
        val retry = waiting.takeIf { all -> all.none { it.second.isNaN() } }?.maxBy { it.second }
        return IngesterLagCheck(
            ok = !stale && age <= max,
            ageSec = age,
            maxSec = max,
            topic = topic,
            lagRecords = records,
            refreshAgeSec = refresh,
            refreshMaxSec = refreshMax,
            retryingSec = retry?.second,
            retryReason = retry?.takeIf { it.second > 0 }?.first,
            error = if (stale) "stale" else null,
        )
    }

    private companion object {
        // Detector · Collector · Notifier 가 ADR #54 로 내놓는 "마지막 성공 뒤 흐른 초"
        const val DETECTOR_GAUGE = "monimo.detector.evaluation.age"
        const val COLLECTOR_GAUGE = "monimo.collector.sampling.refresh.age"
        const val NOTIFIER_GAUGE = "monimo.notifier.delivery.poll.age"

        // Ingester 가 ADR #75 로 내놓는 컨슈머 랙 게이지 (ConsumerLagProbe). 토픽마다 tag 가 붙는다
        const val INGESTER_LAG_AGE_GAUGE = "monimo.ingester.consumer.lag.age"
        const val INGESTER_LAG_RECORDS_GAUGE = "monimo.ingester.consumer.lag.records"
        const val INGESTER_LAG_REFRESH_GAUGE = "monimo.ingester.consumer.lag.refresh.age"

        // Ingester 가 ADR #78 로 내놓는 「못 들어가서 다시 넣고 있는 묶음이 처음 실패한 뒤 지난 초」 (RetryMeter). topic · reason tag
        const val INGESTER_RETRY_WAITING_GAUGE = "monimo.ingester.retry.waiting.seconds"
        val RETRY_REASONS = listOf("transient", "unknown")
    }
}
