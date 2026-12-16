package com.monimo.api.threaddump

import com.monimo.api.common.web.TimeRange
import com.monimo.api.threaddump.dto.ThreadDumpCursor
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository
import java.util.UUID

// ClickHouse thread_dumps 한 줄 = 묶음의 한 장. 시각은 DateTime64(3) 를 epoch ms 로
data class ThreadDumpRow(
    val dumpUuid: UUID,
    val batchUuid: UUID,
    val seq: Int,
    val agentKey: String,
    val serviceName: String,
    val requestedBy: String,
    val requestedAtMs: Long,
    val takenAtMs: Long,
    val requestedCount: Int,
    val intervalMs: Long,
    val threadCount: Int,
    val dump: String?,
    // 자동 덤프를 부른 경보 사건 · 지표. 수동 덤프는 null
    val alertEventUuid: UUID? = null,
    val alertKind: String? = null,
)

// 목록 한 줄 = 묶음 하나. 첫 장의 dump_uuid · thread_count 를 같이 싣는다
data class ThreadDumpBatchRow(
    val batchUuid: UUID,
    val firstDumpUuid: UUID,
    val agentKey: String,
    val serviceName: String,
    val requestedBy: String,
    val requestedAtMs: Long,
    val requestedCount: Int,
    val intervalMs: Long,
    val dumpCount: Int,
    val firstThreadCount: Int,
    val alertEventUuid: UUID?,
    val alertKind: String?,
)

// thread_dumps 는 API server 가 쓰고 읽는 유일한 CH 표다 (ADR #36 · Q16). Ingester 를 거치지 않는다
@Repository
class ThreadDumpRepository(
    @Qualifier("clickHouseJdbcTemplate") private val jdbc: NamedParameterJdbcTemplate,
) {

    fun insert(rows: List<ThreadDumpRow>) {
        // 시각은 ms 로 넘기고 CH 쪽에서 DateTime64(3) 로 바꾼다 — JDBC 타입 변환에 기대지 않으려고
        jdbc.batchUpdate(
            """
            INSERT INTO thread_dumps (agent_id, service_name, dump_uuid, batch_uuid, seq, requested_by, requested_at, taken_at,
                                      requested_count, interval_ms, thread_count, dump, alert_event_uuid, alert_kind)
            VALUES (:agentKey, :serviceName, :dumpUuid, :batchUuid, :seq, :requestedBy, fromUnixTimestamp64Milli(:requestedAtMs),
                    fromUnixTimestamp64Milli(:takenAtMs), :requestedCount, :intervalMs, :threadCount, :dump, :alertEventUuid, :alertKind)
            """.trimIndent(),
            rows.map { row ->
                mapOf(
                    "agentKey" to row.agentKey,
                    "serviceName" to row.serviceName,
                    "dumpUuid" to row.dumpUuid.toString(),
                    "batchUuid" to row.batchUuid.toString(),
                    "seq" to row.seq,
                    "requestedBy" to row.requestedBy,
                    "requestedAtMs" to row.requestedAtMs,
                    "takenAtMs" to row.takenAtMs,
                    "requestedCount" to row.requestedCount,
                    "intervalMs" to row.intervalMs,
                    "threadCount" to row.threadCount,
                    "dump" to row.dump,
                    "alertEventUuid" to (row.alertEventUuid?.toString() ?: ""),
                    "alertKind" to (row.alertKind ?: ""),
                )
            }.toTypedArray(),
        )
    }

    // 최근 요청순 묶음. 본문은 안 읽는다. 한 묶음의 장은 requested_at · batch_uuid 가 같아 줄 단위로 걸러도 묶음이 쪼개지지 않는다.
    // fetch = limit + 1 로 받아 다음 쪽 유무를 안다
    fun findBatchPage(serviceName: String?, agentKey: String?, range: TimeRange?, cursor: ThreadDumpCursor?, fetch: Int): List<ThreadDumpBatchRow> {
        val where = buildList {
            add("1 = 1")
            if (serviceName != null) add("service_name = :serviceName")
            if (agentKey != null) add("agent_id = :agentKey")
            if (range != null) add("requested_at >= fromUnixTimestamp64Milli(:fromMs) AND requested_at < fromUnixTimestamp64Milli(:toMs)")
            if (cursor != null) add("(toUnixTimestamp64Milli(requested_at), batch_uuid) < (:cursorTs, :cursorId)")
        }.joinToString(" AND ")
        val sql = """
            SELECT batch_uuid,
                   argMin(dump_uuid, seq) AS first_dump_uuid,
                   any(agent_id) AS batch_agent_id,
                   any(service_name) AS batch_service_name,
                   any(requested_by) AS batch_requested_by,
                   toUnixTimestamp64Milli(any(requested_at)) AS requested_at_ms,
                   any(requested_count) AS batch_requested_count,
                   any(interval_ms) AS batch_interval_ms,
                   uniqExact(seq) AS dump_count,
                   argMin(thread_count, seq) AS first_thread_count,
                   any(alert_event_uuid) AS batch_alert_event_uuid,
                   any(alert_kind) AS batch_alert_kind
            FROM thread_dumps
            WHERE $where
            GROUP BY batch_uuid
            ORDER BY requested_at_ms DESC, batch_uuid DESC
            LIMIT :fetch
        """.trimIndent()
        val params = mapOf(
            "serviceName" to serviceName,
            "agentKey" to agentKey,
            "fromMs" to range?.from?.toEpochMilli(),
            "toMs" to range?.to?.toEpochMilli(),
            "cursorTs" to cursor?.ts,
            "cursorId" to cursor?.id,
            "fetch" to fetch,
        )
        // 별칭을 열 이름과 다르게 둔다. 같으면 ClickHouse 가 WHERE 의 열을 집계 별칭으로 읽어 ILLEGAL_AGGREGATION 이 난다
        return jdbc.query(sql, params) { rs, _ ->
            ThreadDumpBatchRow(
                batchUuid = UUID.fromString(rs.getString("batch_uuid")),
                firstDumpUuid = UUID.fromString(rs.getString("first_dump_uuid")),
                agentKey = rs.getString("batch_agent_id"),
                serviceName = rs.getString("batch_service_name"),
                requestedBy = rs.getString("batch_requested_by"),
                requestedAtMs = rs.getLong("requested_at_ms"),
                requestedCount = rs.getInt("batch_requested_count"),
                intervalMs = rs.getLong("batch_interval_ms"),
                dumpCount = rs.getInt("dump_count"),
                firstThreadCount = rs.getInt("first_thread_count"),
                alertEventUuid = uuidOrNull(rs.getString("batch_alert_event_uuid")),
                alertKind = rs.getString("batch_alert_kind").ifEmpty { null },
            )
        }
    }

    // 그 파드에서 누가 떴든 sinceMs 이후 가장 최근 덤프 시각(ms). 없으면 null. 수동 덤프 쿨다운 판단용
    fun findLatestRequestedAtMs(agentKey: String, sinceMs: Long): Long? =
        jdbc.query(
            """
            SELECT toUnixTimestamp64Milli(max(requested_at)) AS last_ms, count() AS cnt
            FROM thread_dumps
            WHERE agent_id = :agentKey AND requested_at >= fromUnixTimestamp64Milli(:sinceMs)
            """.trimIndent(),
            mapOf("agentKey" to agentKey, "sinceMs" to sinceMs),
        ) { rs, _ -> if (rs.getLong("cnt") == 0L) null else rs.getLong("last_ms") }.single()

    // 그 파드에서 requestedBy 가 sinceMs 이후 뜬 가장 최근 덤프 시각(ms). 없으면 null. 자동 덤프 쿨다운 판단용
    fun findLatestRequestedAtMs(agentKey: String, requestedBy: String, sinceMs: Long): Long? =
        jdbc.query(
            """
            SELECT toUnixTimestamp64Milli(max(requested_at)) AS last_ms, count() AS cnt
            FROM thread_dumps
            WHERE agent_id = :agentKey AND requested_by = :requestedBy AND requested_at >= fromUnixTimestamp64Milli(:sinceMs)
            """.trimIndent(),
            mapOf("agentKey" to agentKey, "requestedBy" to requestedBy, "sinceMs" to sinceMs),
        ) { rs, _ -> if (rs.getLong("cnt") == 0L) null else rs.getLong("last_ms") }.single()

    // 묶음의 장 전부(seq 순, 본문 포함). uuid 가 묶음이 아니라 한 장의 dump_uuid 여도 그 장의 묶음을 준다 — 옛 화면은 첫 장 uuid 로 연다
    fun findBatch(uuid: UUID): List<ThreadDumpRow> =
        jdbc.query(
            """
            SELECT dump_uuid, batch_uuid, seq, agent_id, service_name, requested_by,
                   toUnixTimestamp64Milli(requested_at) AS requested_at_ms, toUnixTimestamp64Milli(taken_at) AS taken_at_ms,
                   requested_count, interval_ms, thread_count, dump, alert_event_uuid, alert_kind
            FROM thread_dumps
            WHERE batch_uuid = (SELECT batch_uuid FROM thread_dumps WHERE batch_uuid = :uuid OR dump_uuid = :uuid LIMIT 1)
            ORDER BY seq
            LIMIT 1 BY seq
            """.trimIndent(),
            mapOf("uuid" to uuid.toString()),
        ) { rs, _ ->
            ThreadDumpRow(
                dumpUuid = UUID.fromString(rs.getString("dump_uuid")),
                batchUuid = UUID.fromString(rs.getString("batch_uuid")),
                seq = rs.getInt("seq"),
                agentKey = rs.getString("agent_id"),
                serviceName = rs.getString("service_name"),
                requestedBy = rs.getString("requested_by"),
                requestedAtMs = rs.getLong("requested_at_ms"),
                takenAtMs = rs.getLong("taken_at_ms"),
                requestedCount = rs.getInt("requested_count"),
                intervalMs = rs.getLong("interval_ms"),
                threadCount = rs.getInt("thread_count"),
                dump = rs.getString("dump"),
                alertEventUuid = uuidOrNull(rs.getString("alert_event_uuid")),
                alertKind = rs.getString("alert_kind").ifEmpty { null },
            )
        }

    // 수동 덤프 · 옛 줄은 빈 글자로 들어 있다
    private fun uuidOrNull(value: String?): UUID? = value?.takeIf { it.isNotEmpty() }?.let(UUID::fromString)
}
