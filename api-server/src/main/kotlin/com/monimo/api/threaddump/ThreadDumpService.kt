package com.monimo.api.threaddump

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.monimo.api.common.error.ApiException
import com.monimo.api.common.error.ErrorCode
import com.monimo.api.common.web.ApiResponse
import com.monimo.api.common.web.CursorCodec
import com.monimo.api.common.web.TimeRange
import com.monimo.api.config.agent.AgentRepository
import com.monimo.api.config.agent.AgentRow
import com.monimo.api.query.support.NanoTime
import com.monimo.api.threaddump.dto.AutoThreadDumpResponse
import com.monimo.api.threaddump.dto.ThreadDumpCursor
import com.monimo.api.threaddump.dto.ThreadDumpItem
import com.monimo.api.threaddump.dto.ThreadDumpResponse
import com.monimo.api.threaddump.dto.ThreadDumpSummary
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Service
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

// 덤프 설정 (application.yml monimo.thread-dump). timeout = 마지막 장 뒤 Extension 결과가 오기까지의 여유
@ConfigurationProperties("monimo.thread-dump")
data class ThreadDumpProperties(
    val timeout: Duration = Duration.ofSeconds(24),
    // 사람이 같은 파드에 덤프를 다시 뜰 수 있기까지. 0 이면 막지 않는다
    val manualCooldown: Duration = Duration.ofSeconds(60),
)

// 스레드 덤프 요청 · 목록 · 상세 (API 명세 15 · 16 · 17). 요청 한 번에 여러 장(묶음)을 떠서 장마다 CH 한 줄로 남긴다.
// 요청은 Collector 팬아웃 → Extension → CH 저장까지 동기로 끝낸다
@Service
class ThreadDumpService(
    private val agents: AgentRepository,
    private val collectors: CollectorClient,
    private val dumps: ThreadDumpRepository,
    private val objectMapper: ObjectMapper,
    private val props: ThreadDumpProperties,
) {

    // 지금 뜨는 중인 파드. 파드당 묶음은 하나만 — 연타 · 사람과 경보가 겹쳐도 JVM 이 장 수 이상 멈추지 않게
    private val inFlight: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // DB 트랜잭션을 잡지 않는다. 팬아웃(최대 27초) 동안 커넥션을 붙잡을 이유가 없다
    fun request(agentUuid: UUID, requestedBy: String, count: Int?, intervalMs: Long?): ThreadDumpResponse {
        val plan = plan(count ?: DEFAULT_COUNT, intervalMs ?: DEFAULT_INTERVAL_MS)
        val agent = findAgent(agentUuid)
        if (!inFlight.add(agent.agentKey)) throw ApiException(ErrorCode.THREAD_DUMP_IN_PROGRESS)
        try {
            checkManualCooldown(agent)
            return response(dump(agent, requestedBy, plan), agent.agentUuid)
        } finally {
            inFlight.remove(agent.agentKey)
        }
    }

    // Detector 가 경보 때 부르는 자동 덤프 (#164). CPU 는 기본 묶음, HEAP · GC 는 한 장(autoPlan).
    // 파드당 쿨다운 안에 한 번만 — CH 의 최근 덤프가 인스턴스가 여럿이거나 재시작된 뒤를 막는다.
    // 사람이 뜬 덤프는 세지 않는다 — 그 뒤에 일이 났을 수 있어 경보 순간의 모습이 따로 필요하다
    fun autoRequest(agentUuid: UUID, requestedBy: String?, alertEventUuid: UUID?, alertKind: String?): AutoThreadDumpResponse {
        val agent = findAgent(agentUuid)
        if (!inFlight.add(agent.agentKey)) return skipped(agent, lastDumpAtMs = null)
        try {
            val by = requestedBy?.takeIf { it.isNotBlank() } ?: AUTO_REQUESTED_BY
            val since = Instant.now().minus(AUTO_COOLDOWN).toEpochMilli()
            dumps.findLatestRequestedAtMs(agent.agentKey, by, since)?.let { return skipped(agent, it) }
            val kind = alertKind?.takeIf { it.isNotBlank() }
            val rows = dump(agent, by, autoPlan(kind), alertEventUuid, kind)
            val first = rows.first()
            return AutoThreadDumpResponse(
                skipped = false, agentKey = first.agentKey, serviceName = first.serviceName,
                batchUuid = first.batchUuid, dumpUuid = first.dumpUuid, threadCount = first.threadCount, dumpCount = rows.size,
                lastDumpAt = NanoTime.formatMillis(first.requestedAtMs),
            )
        } finally {
            inFlight.remove(agent.agentKey)
        }
    }

    private fun skipped(agent: AgentRow, lastDumpAtMs: Long?) = AutoThreadDumpResponse(
        skipped = true, agentKey = agent.agentKey, serviceName = agent.serviceName,
        batchUuid = null, dumpUuid = null, threadCount = null, dumpCount = null, lastDumpAt = lastDumpAtMs?.let(NanoTime::formatMillis),
    )

    // 자동 덤프도 센다 — 직전에 경보로 뜬 덤프가 있으면 사람은 그것을 보면 된다.
    // 과부하 파드는 묶음 한 번에 앱이 합쳐 2 ~ 8초 멈춰(로컬 실측), 60초면 멈춰 있는 시간이 4 ~ 12% 안이다
    private fun checkManualCooldown(agent: AgentRow) {
        val cooldown = props.manualCooldown
        if (cooldown.isZero) return
        val now = Instant.now().toEpochMilli()
        val last = dumps.findLatestRequestedAtMs(agent.agentKey, now - cooldown.toMillis()) ?: return
        val waitSec = (last + cooldown.toMillis() - now + 999) / 1000
        throw ApiException(
            ErrorCode.TOO_MANY_REQUESTS,
            "같은 파드는 ${cooldown.seconds}초에 한 번만 덤프를 뜰 수 있습니다. ${waitSec}초 뒤에 다시 요청하세요 — 직전 덤프는 덤프 목록에 있습니다.",
        )
    }

    private fun findAgent(agentUuid: UUID): AgentRow =
        agents.findOne(agentUuid) ?: throw ApiException(ErrorCode.NOT_FOUND, "파드를 찾을 수 없습니다.")

    // HEAP · GC 압박 중에는 장마다 정지가 길어져(로컬 과부하에서 최대 5.6초) 세 장이 회신 여유를 넘기고 덤프를 잃는다
    private fun autoPlan(alertKind: String?): DumpPlan =
        if (alertKind in SINGLE_SHEET_KINDS) plan(1, DEFAULT_INTERVAL_MS) else plan(DEFAULT_COUNT, DEFAULT_INTERVAL_MS)

    private fun plan(count: Int, intervalMs: Long): DumpPlan {
        if (count !in 1..MAX_COUNT || intervalMs !in MIN_INTERVAL_MS..MAX_INTERVAL_MS || intervalMs * (count - 1) > MAX_SPAN_MS) {
            throw ApiException(
                ErrorCode.INVALID_REQUEST,
                "count 는 1~$MAX_COUNT, interval_ms 는 $MIN_INTERVAL_MS~$MAX_INTERVAL_MS, interval_ms × (count − 1) 은 $MAX_SPAN_MS 이하여야 합니다.",
            )
        }
        return DumpPlan(count, Duration.ofMillis(intervalMs), props.timeout)
    }

    // 장마다 한 줄. 한 묶음은 requested_at · batch_uuid 가 같다
    private fun dump(agent: AgentRow, requestedBy: String, plan: DumpPlan, alertEventUuid: UUID? = null, alertKind: String? = null): List<ThreadDumpRow> {
        val requestedAtMs = Instant.now().toEpochMilli()
        val result = parse(dumped(agent.serviceName, agent.agentKey, plan), plan)
        val batchUuid = UUID.randomUUID()
        val rows = result.dumps.map {
            ThreadDumpRow(
                dumpUuid = UUID.randomUUID(), batchUuid = batchUuid, seq = it.seq,
                agentKey = agent.agentKey, serviceName = agent.serviceName, requestedBy = requestedBy,
                requestedAtMs = requestedAtMs, takenAtMs = it.takenAtMs,
                requestedCount = result.requestedCount, intervalMs = result.intervalMs,
                threadCount = it.threadCount, dump = it.dump, alertEventUuid = alertEventUuid, alertKind = alertKind,
            )
        }
        dumps.insert(rows)
        log.info(
            "스레드 덤프 묶음 agent={} 장={}/{} elapsed_ms={}",
            agent.agentKey, rows.size, result.requestedCount, result.dumps.map { it.elapsedMs },
        )
        return rows
    }

    private class ExtensionDump(val seq: Int, val takenAtMs: Long, val elapsedMs: Long, val threadCount: Int, val dump: String)
    private class ExtensionResult(val requestedCount: Int, val intervalMs: Long, val dumps: List<ExtensionDump>)

    // Extension 결과. 새 모양은 dumps[], 묶음 이전 Extension 은 taken_at · thread_count · dump 가 맨 위에 한 장 —
    // 이것은 요청과 상관없이 1장 묶음으로 남긴다(그 Extension 은 여러 장을 뜰 줄 모른다).
    // 쓸 수 없는 장은 빼고, 한 장도 안 남으면 저장하지 않는다. 빈 줄이 남으면 자동 덤프 쿨다운이 5분 동안 진짜 덤프를 막는다
    private fun parse(body: String, plan: DumpPlan): ExtensionResult {
        val node = runCatching { objectMapper.readTree(body) }.getOrNull()
        val list = node?.get("dumps")
        val result = if (list != null && list.isArray) {
            val items = list.mapIndexedNotNull { i, it -> item(it, i + 1) }.take(plan.count)
            ExtensionResult(plan.count, plan.interval.toMillis(), items)
        } else {
            ExtensionResult(1, 0, listOfNotNull(node?.let { item(it, 1) }))
        }
        if (result.dumps.isEmpty()) {
            log.warn("읽을 수 없는 덤프 결과 : {}", body.take(200))
            throw ApiException(ErrorCode.THREAD_DUMP_INVALID)
        }
        return result
    }

    private fun item(node: JsonNode, defaultSeq: Int): ExtensionDump? {
        val takenAt = node.get("taken_at")?.takeIf { it.isTextual }?.let { runCatching { Instant.parse(it.asText()) }.getOrNull() }
        val threadCount = node.get("thread_count")?.takeIf { it.canConvertToInt() }?.asInt() ?: 0
        val dump = node.get("dump")?.takeIf { it.isTextual }?.asText().orEmpty()
        if (takenAt == null || threadCount <= 0 || dump.isBlank()) return null
        val seq = node.get("seq")?.takeIf { it.canConvertToInt() }?.asInt() ?: defaultSeq
        val elapsedMs = node.get("elapsed_ms")?.takeIf { it.canConvertToLong() }?.asLong() ?: -1
        return ExtensionDump(seq, takenAt.toEpochMilli(), elapsedMs, threadCount, dump)
    }

    // 200 을 준 한 대의 본문. 전부 "내 에이전트 아님" 이면 폴링이 옮겨 가는 빈틈일 수 있어 한 번 더 묻는다 (합의안 1).
    // 응답이 없는 Collector(Failed)에는 다시 묻지 않는다 — 묶음 길이만큼 한 번 더 기다리게 될 뿐이다
    private fun dumped(service: String, instance: String, plan: DumpPlan): String {
        var outcomes = collectors.threadDump(service, instance, plan)
        if (outcomes.all { it is DumpOutcome.NotReachable }) {
            outcomes = collectors.threadDump(service, instance, plan)
        }
        outcomes.firstOrNull { it is DumpOutcome.Dumped }?.let { return (it as DumpOutcome.Dumped).body }
        // 504 는 에이전트를 쥔 Collector 가 있었다는 뜻이라 "연결 없음" 과 다른 코드로 낸다
        if (outcomes.any { it is DumpOutcome.Timeout }) throw ApiException(ErrorCode.THREAD_DUMP_TIMEOUT)
        throw ApiException(ErrorCode.AGENT_NOT_REACHABLE)
    }

    fun list(serviceName: String?, agentKey: String?, range: TimeRange?, cursor: String?, limit: Int): ApiResponse<List<ThreadDumpSummary>> {
        val after = cursor?.let { CursorCodec.decode<ThreadDumpCursor>(it) }
        val rows = dumps.findBatchPage(serviceName, agentKey, range, after, limit + 1)
        // 커서는 ms 시각이 필요해 줄(row)로 만들고, 화면에는 요약으로 바꿔 준다
        val page = CursorCodec.page(rows, limit) { ThreadDumpCursor(it.requestedAtMs, it.batchUuid.toString()) }
        return ApiResponse(page.data.map(::summary), page.page)
    }

    // 93일 만료와 처음부터 없음은 uuid 만으로 구분할 수 없어 NOT_FOUND 하나로 낸다 (트레이스 상세 #76 과 같은 결정)
    fun get(uuid: UUID): ThreadDumpResponse {
        val rows = dumps.findBatch(uuid).ifEmpty { throw ApiException(ErrorCode.NOT_FOUND, "스레드 덤프를 찾을 수 없습니다.") }
        return response(rows, agents.findUuidByAgentKey(rows.first().agentKey))
    }

    private fun response(rows: List<ThreadDumpRow>, agentUuid: UUID?): ThreadDumpResponse {
        val first = rows.first()
        return ThreadDumpResponse(
            batchUuid = first.batchUuid, agentUuid = agentUuid, agentKey = first.agentKey, serviceName = first.serviceName,
            requestedBy = first.requestedBy, requestedAt = NanoTime.formatMillis(first.requestedAtMs),
            requestedCount = first.requestedCount, intervalMs = first.intervalMs, dumpCount = rows.size,
            dumpUuid = first.dumpUuid, threadCount = first.threadCount, dump = first.dump.orEmpty(),
            dumps = rows.map { ThreadDumpItem(it.dumpUuid, it.seq, NanoTime.formatMillis(it.takenAtMs), it.threadCount, it.dump.orEmpty()) },
            alertEventUuid = first.alertEventUuid, alertKind = first.alertKind,
        )
    }

    private fun summary(row: ThreadDumpBatchRow) = ThreadDumpSummary(
        row.batchUuid, row.firstDumpUuid, row.agentKey, row.serviceName, row.requestedBy, NanoTime.formatMillis(row.requestedAtMs),
        row.requestedCount, row.intervalMs, row.dumpCount, row.firstThreadCount, row.alertEventUuid, row.alertKind,
    )

    private companion object {
        val log: Logger = LoggerFactory.getLogger(ThreadDumpService::class.java)
        const val DEFAULT_COUNT = 3
        const val DEFAULT_INTERVAL_MS = 3_000L
        // 4 · 5장은 더 잡는 것 없이 과부하 파드를 한 묶음에 8 ~ 10초 멈췄다 (로컬 조합 측정)
        const val MAX_COUNT = 3
        const val MIN_INTERVAL_MS = 1_000L
        const val MAX_INTERVAL_MS = 10_000L
        // 묶음 길이 상한. 회신 여유(24초)를 더해도 Collector max-dump-timeout(30초) 안이다 — 넘으면 Collector 가 잘라 회신 여유가 준다
        const val MAX_SPAN_MS = 6_000L
        const val AUTO_REQUESTED_BY = "detector"
        // 경보 지표 이름 (alert_rules.metric_kind)
        val SINGLE_SHEET_KINDS = setOf("HEAP", "GC_TIME")
        // 경보는 사건마다 한 번 뜨지만 CPU · HEAP · GC 가 같은 파드에서 같이 뜨면 덤프 셋이 연달아 간다. 그것을 하나로
        val AUTO_COOLDOWN: Duration = Duration.ofMinutes(5)
    }
}
