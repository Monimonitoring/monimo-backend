package com.monimo.api.threaddump.dto

import java.util.UUID

// 선택. 없으면 3장 · 3000ms. count 1~5, interval_ms 1000~10000, interval_ms × (count − 1) 20000 이하
data class ThreadDumpRequest(
    val count: Int? = null,
    val intervalMs: Long? = null,
)

// 묶음의 한 장. takenAt 은 Extension 이 실제로 뜬 시각
data class ThreadDumpItem(
    val dumpUuid: UUID,
    val seq: Int,
    val takenAt: String,
    val threadCount: Int,
    val dump: String,
)

// 15 · 17번 응답 = 묶음. dumpUuid · threadCount · dump 는 첫 장 값 — 묶음 이전 화면이 그대로 읽는다.
// agentUuid 는 파드가 agents 표에서 사라졌으면 null. dumpCount < requestedCount 면 중간 장에서 실패한 묶음이다
data class ThreadDumpResponse(
    val batchUuid: UUID,
    val agentUuid: UUID?,
    val agentKey: String,
    val serviceName: String,
    val requestedBy: String,
    val requestedAt: String,
    val requestedCount: Int,
    val intervalMs: Long,
    val dumpCount: Int,
    val dumpUuid: UUID,
    val threadCount: Int,
    val dump: String,
    val dumps: List<ThreadDumpItem>,
    // 자동 덤프를 부른 경보 사건과 그 지표(CPU · HEAP · GC_TIME). 경보 내용은 화면이 사건 번호로 경보 API 에서 읽는다. 수동 덤프는 null
    val alertEventUuid: UUID?,
    val alertKind: String?,
)

// 16번 목록 한 줄 = 묶음 하나. 본문(dump)은 뺀다 — 한 장이 수십 KB 다. dumpUuid · threadCount 는 첫 장 값
data class ThreadDumpSummary(
    val batchUuid: UUID,
    val dumpUuid: UUID,
    val agentKey: String,
    val serviceName: String,
    val requestedBy: String,
    val requestedAt: String,
    val requestedCount: Int,
    val intervalMs: Long,
    val dumpCount: Int,
    val threadCount: Int,
    val alertEventUuid: UUID?,
    val alertKind: String?,
)

// Detector 가 경보 때 부르는 자동 덤프 요청 (#164). requestedBy 는 없으면 "detector". alertEventUuid · alertKind 는 덤프를 부른 경보
data class AutoThreadDumpRequest(
    val agentUuid: UUID,
    val requestedBy: String? = null,
    val alertEventUuid: UUID? = null,
    val alertKind: String? = null,
)

// 자동 덤프 응답. skipped 면 batchUuid · dumpUuid · threadCount · dumpCount 는 null 이고
// lastDumpAt 은 쿨다운을 건 직전 덤프 시각(지금 뜨는 중이면 null). dumpUuid · threadCount 는 첫 장 값
data class AutoThreadDumpResponse(
    val skipped: Boolean,
    val agentKey: String,
    val serviceName: String,
    val batchUuid: UUID?,
    val dumpUuid: UUID?,
    val threadCount: Int?,
    val dumpCount: Int?,
    val lastDumpAt: String?,
)

// 목록 커서. requested_at(ms) 내림차순 · batch_uuid 내림차순 키셋
data class ThreadDumpCursor(
    val ts: Long,
    val id: String,
)
