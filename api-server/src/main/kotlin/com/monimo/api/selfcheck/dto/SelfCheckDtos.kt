package com.monimo.api.selfcheck.dto

// Watchdog 이 읽는 자기 점검 결과. 어느 항목이 ok=false 라도 HTTP 는 200 — 판단은 Watchdog 이 한다
data class SelfCheckResponse(
    val postgres: PostgresCheck,
    val detector: AgeCheck,
    val collector: AgeCheck,
    val notifier: AgeCheck,
    val outbox: OutboxCheck,
    val ingester: IngesterLagCheck,
)

// SELECT 1 이 돌아오기까지 걸린 ms. 기한 안에 안 돌아왔으면 ok=false 에 error=timeout
data class PostgresCheck(
    val ok: Boolean,
    val ms: Long,
    val error: String? = null,
)

// 낡음 게이지(ADR #54). age_sec 가 null 이면 게이지를 못 읽은 것 (모듈이 죽었거나 주소가 틀림)
data class AgeCheck(
    val ok: Boolean,
    val ageSec: Double?,
    val maxSec: Long,
    val error: String? = null,
)

// 발송 큐 적체 (#267). oldest_pending_sec 는 PENDING · IN_FLIGHT 중 가장 오래된 줄의 나이, 큐가 비면 null.
// failed_recent 는 최근 창(기본 150초 = 카나리 두 주기 반) 안에 FAILED 가 된 줄 수. ok 는 적체가 max_sec 를 안 넘고 최근 FAILED 가 0 인 것
data class OutboxCheck(
    val ok: Boolean,
    val oldestPendingSec: Long?,
    val failedRecent: Long,
    val maxSec: Long,
    val error: String? = null,
)

// 컨슈머 랙 (ADR #75). Ingester 가 리스너 밖에서 잰 게이지를 읽는다.
// ok · age_sec · max_sec · error 는 AgeCheck 와 같은 칸이다 : Watchdog 이 다른 낡음 항목과 같은 줄로 찍을 수 있게.
//   age_sec          세 토픽 중 가장 오래 밀린 시간(초) = 아직 처리 못 한 첫 레코드가 Kafka 에 들어온 뒤 흐른 시간. 밀린 것이 없으면 0
//   topic            그 토픽 (raw.traces 등)
//   lag_records      그 토픽에 밀린 레코드 수
//   refresh_age_sec  Ingester 가 랙을 마지막으로 끝까지 잰 뒤 흐른 초. refresh_max_sec 를 넘으면 숫자가 낡은 것이라 ok=false · error=stale
//   retrying_sec     Ingester 가 못 넣고 다시 넣고 있는 묶음이 처음 실패한 뒤 흐른 초 (#302, ADR #79). 다시 넣는 것이 없으면 0.
//                    null 이면 모름 : Ingester 가 이 숫자를 안 내놓거나(#300 전 버전) 못 읽었다
//   retry_reason     그 이유. transient = 저장소가 못 받는다 (ClickHouse 가 죽음 · 안 닿음 · 과부하) · unknown = 처음 보는 실패. 다시 넣는 것이 없으면 null
//   읽는 법 : ok=false 인데 retrying_sec 가 0 이면 넣고는 있는데 느린 것, 0 보다 크면 못 넣고 있는 것이다.
//   이 둘은 판정에 안 쓴다 (ok 는 랙으로만 정한다). **물어본 Ingester 가 맡은 파티션의 것만 담긴다** : Ingester 가 여러 대면
//   다른 대가 막혀 있어도 0 으로 나올 수 있다. 랙(age_sec)은 그룹 전체를 재므로 어느 대에 물어도 같다
// error : unreachable = 게이지를 못 읽음 (Ingester 가 죽었거나 · 주소가 틀렸거나 · 막 켜져 아직 한 번도 못 잼) · stale = 읽었지만 Ingester 가 Kafka 에 못 묻고 있음
data class IngesterLagCheck(
    val ok: Boolean,
    val ageSec: Double?,
    val maxSec: Long,
    val topic: String? = null,
    val lagRecords: Double? = null,
    val refreshAgeSec: Double? = null,
    val refreshMaxSec: Long,
    val retryingSec: Double? = null,
    val retryReason: String? = null,
    val error: String? = null,
)
