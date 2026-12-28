# API 명세 v3 (Notion 3c7d..5f46, 수집 2026-09-21)

## §0 공통 규약 요약

**기본 경로**
- `/api/v1` : 화면이 부르는 API server 의 업무용 경로 (예: `GET /api/v1/applications`)
- `/api/v1/internal/**` : 내부 전용(우리 서비스끼리만, Detector·Watchdog 이 API server 에 물을 때)
- `/actuator/health/liveness` · `/actuator/health/readiness` : 접두 예외 ① : 쿠버네티스 헬스체크 전용 (재범 「헬스체크」 정리 2026-09-30 의 H1 · H2 · H3 를 반영. 옛 `/healthz` · `/readyz` · `{"status":"ok"}` · 서비스 6개는 폐기). 헤더·쿼리·본문 없음, 응답은 `{"status":"UP"}` / `{"status":"DOWN"}` 한 줄, 상태 코드 200 / 503. 서비스 5개(API server·Collector·Detector·Notifier·Ingester)가 관리 포트에 연다(다섯 모두 켰다. API server 는 `#162`). Watchdog 은 Lambda 라 HTTP 주소가 없다(Healthchecks.io 핑으로 증명). `readiness` 확인 대상: 다섯 모두 **저장소를 보지 않는다**(API server `#162` · Collector·Ingester `#135` · Detector·Notifier `#211`. 자기 상태만. 저장소가 하나라 흔들리면 파드가 전부 동시에 빠지고 Collector 가 빠지면 에이전트가 신호를 버린다, ADR `#58`). 다섯 모두 **업무 포트에도 `/livez` · `/readyz`** 를 추가로 열고 쿠버네티스는 그쪽을 쏜다(관리 포트만 보면 업무 포트가 막혀도 통과하므로. Collector·Ingester `#135` · API server `#162` · Detector·Notifier `#211`). 관리 포트 번호: Collector 18081 · Ingester 18082(**업무 포트 + 10000**, `#148` · ADR `#61`. `#135` 의 +10 은 쇼핑몰 order · payment 호스트 포트 8091 · 8092 와 겹쳤다), Detector·Notifier 18083 · 18084(`#137`), API server 18080(`#162`)
- 문 35 의 `level` **값 범위는 여섯 + 빈 글자로 닫혀 있다** : `TRACE` · `DEBUG` · `INFO` · `WARN` · `ERROR` · `FATAL`, 그리고 severity 를 알 수 없을 때 `""`. Ingester 가 OTel `severity_number` 를 기준으로 그 여섯에 맞춰 넣고, 표에 없는 글자는 그대로 넣지 않는다(ADR `#59`). 그래서 필터 목록을 `SELECT DISTINCT level` 로 만들면 안 된다 : 지금 로컬 표의 세 값은 가짜 데이터가 SQL 로 직접 넣은 글자다
- `/internal/thread-dump` · `/internal/channels/test` : 접두 예외 ② — Collector·Notifier 가 여는 서비스 간 문. `/api/v1` 없음
- 형식: JSON(`application/json; charset=utf-8`), 시간대: UTC·ISO 8601 (예: `2026-09-14T10:20:30Z`)

**인증·인가 5종**
| 권한 표기 | 뜻 | 통과 대상 | 개수 |
|---|---|---|---|
| 공개 | 출입증 불필요 | 누구나 (로그인·재발급 2개, 헬스체크는 별도) | 2 |
| VIEWER+ | 로그인만 하면 됨 | VIEWER·ADMIN 둘 다, 읽는 문 | 29 |
| ADMIN | 관리자만 | ADMIN만, 값을 바꾸는 문 전부 | 14 |
| 내부 | 우리 서비스끼리만 | 클러스터 내부, JWT 대신 내부 토큰 | 5 |
| 에이전트 | 감시 대상 앱의 OTel Java Agent | mTLS 클라이언트 인증서(FN-12), gRPC 3개만 | 3 |

**공통 헤더**
- `Authorization: Bearer <JWT>` — VIEWER+·ADMIN 요청
- `Content-Type: application/json` — 본문 있는 POST/PUT/PATCH
- `X-Internal-Token: <내부 토큰>` — 내부 문 7개(`/api/v1/internal/**` 5개, `/internal/thread-dump`, `/internal/channels/test`), Authorization 미사용
- `X-Request-Id` — 모든 응답에 서버가 UUID로 부여 (장애 문의 시 사용)
- `429 TOO_MANY_REQUESTS`에만 `Retry-After` 헤더 동봉

**응답 봉투**
- 성공(단건): `{ "data": {...} }`
- 성공(목록): `{ "data": [...], "page": { "next_cursor": "...", "limit": 50 } }`
- 실패: `{ "error": { "code": "...", "message": "..." } }`
- `data`와 `error`는 절대 함께 나오지 않음

**에러 코드 (일반)**: 400 INVALID_REQUEST · 401 UNAUTHENTICATED · 403 FORBIDDEN · 404 NOT_FOUND · 409 CONFLICT · 422 UNPROCESSABLE · 429 TOO_MANY_REQUESTS · 500 INTERNAL_ERROR · 503 UPSTREAM_UNAVAILABLE

**에러 코드 (도메인)**: 409 CONFIG_VERSION_CONFLICT(설정 동시수정) · 409 APPLICATION_NAME_TAKEN(서비스명 중복) · 409 RULE_CHANNEL_DUPLICATE(규칙-채널 중복) · 404 SIGNAL_EXPIRED(TTL 만료: 트레이스·덤프 93일, 로그 97일) · 422 TIME_RANGE_TOO_WIDE(시간범위 상한 초과) · 422 QUERY_TOO_LARGE(ClickHouse 가 읽을 행이 30억을 넘을 쿼리를 읽기 전에 거절, #289) · 503 AGENT_NOT_REACHABLE(파드를 든 Collector 없음) · 503 THREAD_DUMP_TIMEOUT(팬아웃 응답 시간초과)

**페이징**: 쪽 번호 대신 커서. `limit`(기본 50, 최대 500) · `cursor`(직전 응답의 `page.next_cursor`, 마지막 쪽이면 `null`). 예외: 스캐터 차트(`GET /traces/scatter`)의 `limit`은 점 개수 상한이며, 초과 시 서버가 격자로 접어 `mode`가 `raw`→`bucketed`로 바뀜(FN-47, 사용자가 아니라 시스템이 결정).

**시간 범위 공통 파라미터**: `from`(필수, 시작 포함) · `to`(필수, 끝 제외) · `step`(선택, 초 단위, 기본 60 — 60 미만 원본, 60 이상 1분 롤업, 3600 이상 1시간 롤업을 서버가 자동 선택, FN-47). `from`≥`to`(같거나 늦음)면 422 UNPROCESSABLE, 범위 초과 시 422 TIME_RANGE_TOO_WIDE — 상한은 기본 7일(`to`−`from` 길이), 더 긴 범위가 필요한 API는 그 API에서만 상한을 늘린다(`metrics/series` : 원본 7일 · 1분 롤업 90일 · 1시간 롤업 365일).

**식별자 규칙**: 숫자 `id`는 절대 외부 노출 안 함. 서비스·파드·규칙·채널·경보·설정·사용자·덤프는 경로/본문에서 **UUID**. 신호 조회 시 서비스는 `service_name`(문자열, `applications.name`과 동일 글자), 파드는 `agent_key`(문자열, CH의 `agent_id`와 동일값, PG 숫자 FK `agent_id`와 혼동 방지). 트레이스는 `trace_id`(외부 발급 문자열), 스레드 덤프는 묶음 `batch_uuid` · 한 장 `dump_uuid`(CH `thread_dumps`). 공통 쿼리 파라미터명 7개로 통일: `from`·`to`·`step`·`cursor`·`limit`·`service_name`·`agent_key`.

---

## REST API (50행)

| # | 서비스 | Method | Path | 설명 | 요청 주요 필드 | 응답 주요 필드 | 관련 기능 |
|---|---|---|---|---|---|---|---|
| 1 | API server | POST | /api/v1/agents/{agentUuid}/thread-dumps | 지금 이 파드의 스레드 덤프 묶음(여러 장)을 동기로 요청 (권한 ADMIN). 같은 파드의 묶음이 도는 중이면 409 THREAD_DUMP_IN_PROGRESS, 같은 파드에 60초 안의 덤프(사람 · 자동 모두)가 있으면 429 TOO_MANY_REQUESTS(몇 초 뒤에 다시인지 message 에), Extension 결과를 읽을 수 없으면 502 THREAD_DUMP_INVALID | body: count?(1~3, 기본 3), interval_ms?(1000~10000, 기본 3000, interval_ms × (count − 1) ≤ 6000 — 회신 여유 24초를 더해도 Collector 상한 30초 안) | batch_uuid, agent_uuid, agent_key, service_name, requested_by, requested_at, requested_count, interval_ms, dump_count, dumps[{dump_uuid, seq, taken_at, thread_count, dump}], 첫 장 값 dump_uuid · thread_count · dump, alert_event_uuid · alert_kind(자동 덤프를 부른 경보, 수동은 null) | FN-39, thread_dumps |
| 2 | API server | GET | /api/v1/internal/service-health | 서비스별 1분 호출수·에러수·지연 백분위 (권한 내부) | service_name?, from, to, step?(60 이상 · 60의 배수, 그 외 400) | ts_min, service_name, cnt, err_cnt, cnt_4xx, cnt_5xx, p50/p95/p99_ms (요청 0건인 버킷은 행 없음) | FN-27, FN-29, service_health_1m |
| 3 | API server | GET | /api/v1/errors | 실패한 스팬 목록(예외 타입·메시지·상태코드) (권한 VIEWER+) | service_name(등록된 서비스가 아니면 404), from, to, agent_key?, http_status?, exception_type?(셋 다 정확히 같은 값), cursor?, limit? | trace_id, span_id, start_time(나노초 9자리), duration_ns, service_name, agent_key, span_name, span_kind, status_code, http_status(HTTP 아닌 스팬은 null), exception_type · exception_message(예외 이벤트가 없으면 null). status_code = ERROR 인 모든 종류의 스팬, 시간 역순 | FN-23, spans |
| 4 | API server | GET | /api/v1/internal/canary/freshness | 가장 최근 카나리 신호가 몇 초 전인지 (권한 내부) | service_name?(없으면 모든 서비스 중 가장 최근 카나리) | service_name, last_signal_at, age_sec, threshold_sec(기본 180, `MONIMO_CANARY_THRESHOLD_SEC`), fresh(age_sec ≤ threshold_sec). 카나리는 서비스 이름이 아니라 스팬의 표식 `attributes['monimo.canary']` 로 찾는다(ADR #41). 최근 24시간에 카나리가 한 건도 없으면 404 가 아니라 200 · fresh=false · last_signal_at · age_sec 는 null | FN-55, #01 #18 #41, spans |
| 4-1 | API server | POST | /api/v1/internal/thread-dumps | Detector 가 CPU · HEAP · GC 경보 때 부르는 자동 스레드 덤프 (권한 내부, #164). 1번과 같은 팬아웃 · 저장. 장 수는 경보 지표로 정한다 : CPU 는 기본 묶음(3장 · 3초), HEAP · GC_TIME 은 한 장. 그 파드에 5분 안의 자동 덤프가 있거나 묶음이 도는 중이면 뜨지 않고 200 + skipped. 사람이 뜬 덤프는 쿨다운에 세지 않는다 | body: agent_uuid, requested_by?(기본 detector), alert_event_uuid?, alert_kind?(덤프를 부른 경보 사건 · 지표, 덤프에 남는다) | skipped, agent_key, service_name, batch_uuid · dump_uuid(첫 장) · thread_count(첫 장) · dump_count(skipped 면 null), last_dump_at(skipped 면 쿨다운을 건 직전 덤프 시각) | FN-39, thread_dumps |
| 5 | API server | GET | /api/v1/traces/scatter | 스캐터 차트 점 데이터, 과다시 버킷 집계 (권한 VIEWER+) | service_name(등록된 서비스가 아니면 404), from, to, agent_key?, limit?(점 상한, 기본 5000 · 최대 20000) | mode(raw/bucketed), total_count(접기 전 요청 수), points[trace_id, start_time(ms 3자리), duration_ms, is_error(true/false), http_status(HTTP 아니면 null), span_name, agent_key]. bucketed = (시간 칸 × 응답시간 칸(로그 간격) × 성공/실패) 격자마다 가장 느린 실제 요청 하나를 대표 점으로 — 점 모양은 raw 와 같다 | FN-41, FN-42, transactions |
| 6 | API server | GET | /api/v1/applications/{applicationUuid} | 서비스 하나의 상세 (권한 VIEWER+) | (경로만) | application_uuid, name, display_name, description, system, created_at, updated_at, agent_count | FN-17, applications |
| 7 | API server | PATCH | /api/v1/alert-channels/{alertChannelUuid}/enabled | 채널을 잠시 끄거나 켠다 (권한 ADMIN) | body: enabled | alert_channel_uuid, enabled, updated_at | FN-30, alert_channels.enabled |
| 8 | API server | PATCH | /api/v1/applications/{applicationUuid} | 표시명·설명·system 수정(name은 불변) (권한 ADMIN) | body: display_name?, description?, system?(빈칸이면 400) | application 상세 | FN-17, applications |
| 9 | API server | GET | /api/v1/traces/heatmap | 1분×지연구간 격자의 건수 (권한 VIEWER+) | service_name(등록된 서비스가 아니면 404), from, to, step?(기본 60 · 60 이상 60의 배수, 그 외 400) | bucket_width_ms(50), step, cells[ts_min, latency_bucket(= floor(응답시간 / bucket_width_ms)), is_error(true/false), cnt]. 요청이 0건인 칸은 행이 없다. 합계는 스캐터 total_count 와 같다. 가로 칸(범위 / step)이 2000개를 넘으면 422 TIME_RANGE_TOO_WIDE | FN-44, heatmap_1m |
| 10 | API server | POST | /api/v1/alert-rules | 경보 규칙 생성 (권한 ADMIN) | body: application_uuid, name, metric_kind, operator, threshold, window_sec, severity, enabled, channel_uuids | alert_rule_uuid + 규칙 상세 + channels[] | FN-24, FN-25, alert_rules |
| 11 | API server | PUT | /api/v1/alert-rules/{alertRuleUuid}/channels | 규칙-채널 연결 목록 전체 교체 (권한 ADMIN) | body: channel_uuids[] | alert_rule_uuid, channels[] | FN-24, alert_rule_channels |
| 12 | API server | GET | /api/v1/stats/urls | URL별 호출수·에러율·p50/p95/p99 (권한 VIEWER+) | service_name(등록된 서비스가 아니면 404), from, to, agent_key?, cursor?, limit? | span_name, cnt, err_cnt, error_rate(0~1, 소수 넷째 자리), p50/p95/p99_ms(정수) — 받은 요청(SERVER 스팬)만 URL 마다 합친다. 호출 많은 순, 같으면 이름 순. 요청이 없으면 빈 목록 | FN-45, url_stats_1m |
| 13 | API server | POST | /api/v1/applications | 서비스 신규 등록. 등록과 동시에 application_configs 한 줄(sampling_rate 0.01, version 1)을 만든다 (권한 ADMIN) | body: name, display_name, description, system?(안 보내면 shop) | application 상세 | FN-17, applications |
| 14 | API server | GET | /api/v1/traces/{traceId} | 트레이스 전체 스팬을 부모-자식 트리로 조립 (권한 VIEWER+) | path: traceId(16진수 32글자, 그 외 400) | trace_id, span_count, services, root(트리: span_id, parent_span_id(루트는 null), service_name, agent_key, start_time(나노초 9자리), duration_ns, status_code, http_status(HTTP 아닌 스팬은 null), events, children). 부모 스팬 없는 스팬이 2개 이상이면 `span_id` 가 빈 "(누락된 구간)" 자리를 루트로 두고 그 아래에 나란히 둔다. 스팬이 없으면 404 NOT_FOUND | FN-19, FN-20, spans |
| 15 | API server | GET | /api/v1/metrics/series | Inspector 시계열(원본/1분/1시간 자동 선택) (권한 VIEWER+) | service_name(등록된 서비스가 아니면 404), metric_name, from, to, agent_key?, step?(없으면 기간에 맞춰 서버가 고른다 — 점 400개 이하가 되는 가장 작은 간격. 60 이상은 60의 배수 · 3600 이상은 3600의 배수) | metric_name, source_table(step 60 미만 metrics_raw · 60 이상 metrics_1m · 3600 이상 metrics_1h), step, series[agent_key, attributes, is_counter, points(ts_min, avg/min/max/last_v)] — 줄은 파드 × 속성 조합. is_counter 가 true 인 줄(켜진 뒤 총합, GC 시간 합 · 횟수 등)은 점마다 그 칸에 늘어난 양을 네 값에 똑같이 준다(같은 파드 · 같은 줄 안에서 앞 칸과 빼고, 음수면 재시작이라 그 칸은 뺀다. 첫 칸은 범위 앞 5분 안의 값과 뺀다). 데이터가 없으면 404 가 아니라 빈 series. 범위 상한: 원본 7일 · 1분 90일 · 1시간 365일, 한 줄 2000점 초과는 422 TIME_RANGE_TOO_WIDE | FN-33, FN-37, metrics_raw/1m/1h |
| 16 | API server | GET | /api/v1/alert-events | 터진 경보 목록(기본 FIRING) (권한 VIEWER+) | service_name?, state?, severity?, from?, to?, cursor?, limit? | alert_event_uuid, alert_rule_uuid, rule_name, service_name, agent_key, fingerprint, state, severity, observed_value, fired_at, resolved_at | FN-28, FN-50, alert_events |
| 17 | API server | PUT | /api/v1/alert-channels/{alertChannelUuid} | 채널 설정 수정 (권한 ADMIN) | body: name, type, config(webhook_url, channel 등) | 채널 상세 | FN-30, alert_channels |
| 18 | API server | GET | /api/v1/applications | 감시 대상 서비스 목록(드롭다운) (권한 VIEWER+) | cursor?, limit? | application 목록(줄마다 system 포함) + page | FN-17, FN-52, applications |
| 19 | API server | POST | /api/v1/alert-channels/{alertChannelUuid}/test | 채널로 시험 메시지 한 번 발송 (권한 ADMIN) | (본문 없음) | alert_channel_uuid, type, result(SUCCESS/FAILED), response, tested_at | FN-30, alert_channels |
| 20 | API server | GET | /api/v1/auth/me | 로그인한 사용자 이름·역할 조회 (권한 VIEWER+) | 없음 | user_uuid, email, name, role, created_at | FN-17, users |
| 21 | API server | GET | /api/v1/agents/{agentUuid}/active-threads | 현재 스레드 수(jvm.thread.count 최신값) (권한 VIEWER+) | (경로만. UUID 모양이 아니면 400) | agent_uuid, agent_key, service_name, metric_name(jvm.thread.count), ts_min(그 값이 찍힌 1분), last_v(속성별로 나뉜 줄을 더한 값). 파드가 없거나(제외된 서비스 포함) 최근 1시간 안에 값이 없으면 404 | FN-38, metrics_1m · agents |
| 22 | API server | GET | /api/v1/applications/{applicationUuid}/agents | 그 서비스에 속한 파드 목록 (권한 VIEWER+) | status?, cursor?, limit? | agent 목록(agent_uuid, service_name, agent_key, hostname, ip, jvm_version, agent_version, status) | FN-37, agents |
| 23 | API server | GET | /api/v1/alert-rules/{alertRuleUuid} | 경보 규칙 하나의 상세 (권한 VIEWER+) | (경로만) | 규칙 상세 + channels[] | FN-24, alert_rules |
| 24 | API server | GET | /api/v1/alert-events/{alertEventUuid}/notifications | 이 경보를 어디로 몇 번 보냈는지 (권한 VIEWER+) | cursor?, limit? | notification_uuid, alert_channel_uuid, channel_name, type, result, retry_count, response, sent_at | FN-31, FN-32, notification_history |
| 25 | API server | GET | /api/v1/metrics/names | 실제 들어온 지표 이름 목록(드롭다운) (권한 VIEWER+) | service_name(등록된 서비스가 아니면 404), from?, to?(빠지면 최근 1시간. to 만 빠지면 지금, from 만 빠지면 to 의 1시간 전. 최대 7일) | metric_name, attribute_keys[] — 페이지 봉투 없는 배열. 이름 · 속성 키 모두 글자 순. 들어온 지표가 없으면 404 가 아니라 빈 배열 | FN-37, metrics_raw |
| 26 | API server | GET | /api/v1/traces/transactions | 드래그한 사각영역(시각×응답시간) 내 요청 목록 (권한 VIEWER+) | service_name(등록된 서비스가 아니면 404), from, to, agent_key?, min/max_duration_ms?(양 끝 포함, 음수 400 · min > max 422), is_error?(true/false, 1/0 도 받음), cursor?, limit? | trace_id, start_time(ms 3자리), duration_ms, service_name, agent_key, span_name, is_error(true/false), http_status(HTTP 아니면 null). 느린 요청부터(duration_ms 내림차순 → 최신순) | FN-43, transactions |
| 27 | API server | GET | /api/v1/agents/{agentUuid} | 파드 하나의 상세 (권한 VIEWER+) | (경로만) | agent_uuid, application_uuid, service_name, agent_key, hostname, ip, jvm_version, agent_version, status, first_seen_at, updated_at | FN-48, agents |
| 28 | API server | POST | /api/v1/auth/refresh | 만료된 출입증(JWT) 재발급 (권한 공개, refresh_token 필요) | body: refresh_token | access_token, expires_in | FN-17, users |
| 29 | API server | GET | /api/v1/applications/{applicationUuid}/config | 현재 적용 중인 설정(샘플링률·판번호) 조회 (권한 VIEWER+) | (경로만) | application_config_uuid, sampling_rate, version, updated_by, updated_at | FN-48, application_configs |
| 30 | API server | PUT | /api/v1/alert-rules/{alertRuleUuid} | 기준값·구간·심각도 수정 (권한 ADMIN) | body: name, metric_kind, operator, threshold, window_sec, severity | 규칙 상세 | FN-24, alert_rules |
| 31 | API server | POST | /api/v1/auth/login | 이메일·비밀번호로 로그인 (권한 공개) | body: email, password | access_token, refresh_token, expires_in, user(user_uuid, email, name, role) | FN-17, users |
| 32 | API server | POST | /api/v1/auth/logout | 재발급 토큰 무효화 (권한 VIEWER+) | body: refresh_token | result: LOGGED_OUT | FN-17, users |
| 33 | API server | GET | /api/v1/alert-channels/{alertChannelUuid} | 채널 하나의 상세(비밀값은 가림) (권한 ADMIN) | (경로만) | 채널 상세(config 마스킹) | FN-30, alert_channels |
| 34 | API server | GET | /api/v1/thread-dumps | 찍어둔 스레드 덤프 묶음 목록(본문 제외, 한 줄 = 묶음 하나) (권한 VIEWER+) | service_name?, agent_key?, from?, to?, cursor?, limit? | batch_uuid, dump_uuid(첫 장), agent_key, service_name, requested_by, requested_at, requested_count, interval_ms, dump_count, thread_count(첫 장), alert_event_uuid, alert_kind | FN-39, thread_dumps |
| 35 | API server | GET | /api/v1/logs | 로그 검색 (권한 VIEWER+) | service_name?(없으면 모든 서비스 — trace_id 만으로 연결 로그를 모을 때), from(보관 97일보다 오래되면 404 SIGNAL_EXPIRED), to, agent_key?, `level?`(아래 값 범위. 쉼표로 여러 개 · 대소문자 무관 · 여섯 밖이면 400), logger?(앞부분 일치), trace_id?(같은 값), q?(본문에 포함 · 대소문자 무관), cursor?, limit? | ts(ms 3자리), service_name, agent_key, level, logger, thread, message, trace_id · span_id(요청과 이어지지 않으면 빈 글자), attributes. 시각 역순 | FN-61, logs |
| 36 | API server | GET | /api/v1/errors/timeline | 시간대별 에러 건수(상태코드 대역·예외타입별) (권한 VIEWER+) | service_name(등록된 서비스가 아니면 404), from, to, step?(60 이상 · 60의 배수, 그 외 400) | step, series[ts_min, http_status_class(5xx · 4xx · other), exception_type(예외 이벤트가 없으면 null), cnt]. 세는 대상은 에러 목록(#3)과 같고, 건수가 0인 칸은 행이 없다 | FN-46, spans |
| 37 | API server | POST | /api/v1/alert-channels | 채널 등록 (권한 ADMIN) | body: name, type, config(webhook_url, channel), enabled | 채널 상세 | FN-30, alert_channels |
| 38 | API server | DELETE | /api/v1/applications/{applicationUuid} | 감시 대상에서 제외(deleted_at 기록, 규칙 · 파드 · 이력은 남는다. 이후 목록 · 조회에서 빠진다) (권한 ADMIN) | (경로만) | application_uuid, result: DELETED | FN-17, applications |
| 39 | API server | PUT | /api/v1/applications/{applicationUuid}/config | 샘플링률 변경(version+1, 낙관적 잠금) (권한 ADMIN) | body: sampling_rate, expected_version | application_config_uuid, sampling_rate, version, updated_by, updated_at | FN-49, application_configs |
| 40 | API server | GET | /api/v1/internal/agents/active | 최근 구간 데이터를 보낸 파드 목록(AGENT_DOWN 판정용) (권한 내부) | service_name?(없으면 전체 서비스), from, to | service_name, agent_key, last_signal_at, source — 파드당 한 줄. spans · metrics_raw 중 더 최근 시각과 그 표 이름. agent_id 가 빈 데이터는 제외, 구간에 데이터가 없는 파드는 응답에 없다 | FN-29, #35, spans/metrics_raw |
| 41 | API server | GET | /api/v1/server-map | 서비스 간 호출량·에러수·평균소요시간 (권한 VIEWER+) | service_name?(주면 그 서비스의 간선 **과 그 이웃이 나가는 간선**까지 두 겹. 한 겹만 주면 이웃이 쓰는 DB · 외부가 사라진다, `#259`), from, to | nodes[service_name, cnt, err_cnt](요청을 받은 우리 서비스만. DB · 외부 · 메시징은 간선의 callee_kind 로 화면이 만든다), edges[caller_service, callee_service, callee_kind(SERVICE · DB · EXTERNAL · MESSAGING), cnt, err_cnt, avg_duration_ms(소수 첫째 자리)]. MESSAGING 은 비동기 구간이고 간선이 둘로 쪼개진다(보낸 서비스 → 큐 · 큐 → 읽은 서비스, `#259`) | FN-21, FN-22, server_map_1m · service_health_1m |
| 42 | API server | GET | /api/v1/alert-channels | 채널 목록(SLACK·EMAIL·WEBHOOK·PAGERDUTY) (권한 VIEWER+) | type?, enabled?, cursor?, limit? | 채널 목록 + page | FN-30, alert_channels |
| 43 | API server | GET | /api/v1/alert-rules/{alertRuleUuid}/channels | 이 규칙이 터지면 어디로 가는지 (권한 VIEWER+) | (경로만) | alert_rule_uuid, channels[] | FN-24, alert_rule_channels |
| 44 | API server | PATCH | /api/v1/alert-rules/{alertRuleUuid}/enabled | 규칙 켜기/끄기 (권한 ADMIN) | body: enabled | alert_rule_uuid, enabled, updated_at | FN-50, alert_rules.enabled |
| 45 | API server | GET | /api/v1/alert-events/{alertEventUuid} | 경보 하나의 상세(규칙·파드·실측값) (권한 VIEWER+) | (경로만) | alert_event 상세 + threshold, operator, window_sec, metric_kind | FN-28, alert_events |
| 46 | API server | GET | /api/v1/thread-dumps/{uuid} | 덤프 묶음의 장 전부를 본문까지 조회 (권한 VIEWER+). 한 장의 dump_uuid 를 줘도 그 장의 묶음을 준다 | path: uuid(batch_uuid 또는 dump_uuid) | 1번 응답과 같은 모양 | FN-39, thread_dumps |
| 47 | API server | GET | /api/v1/agents | 파드 전체 목록 (권한 VIEWER+) | service_name?, status?, cursor?, limit? | agent 목록 + page | FN-48, agents |
| 48 | API server | GET | /api/v1/alert-rules | 경보 규칙 목록 (권한 VIEWER+) | service_name?, enabled?, severity?, cursor?, limit? | 규칙 목록 + page | FN-24, alert_rules |
| 49 | Collector | POST | /internal/thread-dump | API server 의 팬아웃 수신용. 그 에이전트의 폴링을 쥐고 있으면 count 장을 interval_ms 간격으로 떠 오게 해서 반환, 쥐고 있지 않으면 503 AGENT_NOT_REACHABLE, 늦으면 504 (권한 내부) | body: service, instance, timeout_ms(마지막 장 뒤 회신 여유), count?(기본 1), interval_ms?(기본 0) | Extension 결과 그대로: service, instance, format, dumps[{seq, taken_at, elapsed_ms, thread_count, dump}] | FN-39, #31 #36 |
| 50 | Notifier | POST | /internal/channels/test | API server 가 대행 요청 시 채널로 시험 메시지 실발송 후 성공/실패 반환 (권한 내부) | body: type, config(webhook_url, channel 등) | result(SUCCESS/FAILED), response | FN-30, alert_channels |
| 51 | API server | GET | /api/v1/internal/metrics/gc-time | 파드별 1분 GC 시간 · 횟수(GC_TIME 판정용) (권한 내부) | service_name?(없으면 전체 서비스), from, to | service_name, agent_key, ts_min, gc_time_ms, gc_count — jvm.gc.duration.sum · .count 총합을 GC 종류별로 1분 증가량으로 뺀 뒤 파드 · 1분마다 더한다(원본 단위 초 → ms). 증가량은 두 점의 실제 간격으로 나눠 60초치로 맞추고, 두 점 사이에 통째로 든 빈 1분은 같은 값으로 채운다(간격 150초 초과는 안 채움). 재시작으로 뺄 수 없는 1분 · 값이 없는 1분 · 시간 줄 없이 횟수 줄만 온 1분은 행이 없다(0ms 로 채우지 않는다). 총합 표시(is_counter)가 없는 옛 줄은 안 센다 | FN-29, metrics_raw |
| 52 | API server | GET | /api/v1/internal/self-check | Watchdog 이 카나리 뒤에 부르는 자기 점검 (권한 내부, #226 · #267). PG 와 Detector · Collector · Notifier 멈춤, 발송 큐 적체를 밖에서 보는 유일한 문 | (없음) | postgres{ok, ms, error?} · detector{ok, age_sec, max_sec, error?} · collector{같은 꼴} · notifier{같은 꼴} · outbox{ok, oldest_pending_sec, failed_recent, max_sec, error?} · ingester{ok, age_sec, max_sec, topic?, lag_records?, refresh_age_sec?, refresh_max_sec, retrying_sec?, retry_reason?, error?}. ingester 는 컨슈머 랙이다(ADR #75 · #77 · #79) : age_sec = 세 토픽 중 커밋 안 된 가장 오래된 레코드의 나이, 60초 넘으면 ok=false. Ingester 가 랙을 60초 넘게 못 쟀으면 error=stale, 게이지를 못 읽으면 error=unreachable. retrying_sec · retry_reason 은 **판정에 안 쓰는 원인 칸**이다 : Ingester 가 못 넣고 다시 넣는 중인 초와 이유(transient = 저장소가 못 받음 · unknown = 처음 보는 실패). ok=false 인데 retrying_sec 가 0 이면 넣고는 있는데 느린 것, 0 보다 크면 못 넣고 있는 것. null 이면 모름(옛 Ingester). 물어본 Ingester 가 맡은 파티션의 것만 담긴다. postgres 는 SELECT 1 이 5초 안에 오면 ok, 아니면 error=timeout — PG 가 죽어도 Hikari 30초를 기다리지 않고 기한에 답한다. detector · collector · notifier 는 관리 포트의 낡음 게이지(ADR #54 `monimo.detector.evaluation.age` · `monimo.collector.sampling.refresh.age` · `monimo.notifier.delivery.poll.age`)를 읽어 180초 넘으면 ok=false, 못 읽으면 age_sec null · error=unreachable. notifier 게이지는 "큐 읽기 성공" 이지 발송 성공이 아니라서 outbox 가 따로 있다 : `notification_outbox` 의 PENDING · IN_FLIGHT 중 가장 오래된 줄 나이(비면 null)가 180초 넘거나 최근 150초(카나리 두 주기 반 : 한 주기를 놓쳐도 잡고, FAILED 는 끝난 사건이라 길게 두면 매 주기 같은 알림이 온다) FAILED(failed_recent)가 1 이상이면 ok=false — 웹훅이 틀리면 75초 안에 FAILED 가 되어 나이만으로는 못 잡는다. Notifier 가 죽어도 · Slack 웹훅이 틀려도 · 서킷이 열려도 여기 드러난다. **어느 항목이 틀려도 HTTP 200** : 판단은 Watchdog 이 한다 | monimo-watchdog #20 · #24 |
| 53 | API server | GET | /api/v1/internal/metrics/cpu-heap | 파드별 1분 CPU 사용률 · heap 사용량(CPU · HEAP 판정용) (권한 내부) | service_name?(없으면 전체 서비스), from, to | service_name, agent_key, ts_min, cpu_pct, heap_used_bytes, heap_limit_bytes, heap_pct — cpu_pct = jvm.cpu.recent_utilization 1분 평균 × 100. heap = jvm.memory.used · jvm.memory.limit 중 Attribute jvm.memory.type=heap 인 줄의 1분 마지막 값을 풀마다 더한 것, heap_pct = used / limit × 100(소수 둘째 자리). 안 온 값은 null(limit 이 없으면 heap_limit_bytes · heap_pct null). 두 점 간격이 150초 이하면 사이의 빈 1분을 앞 값으로 채우고, 더 길면 행이 없다 | FN-29, metrics_raw |

비고: 위 표의 "요청 주요 필드"에서 `?`는 선택 파라미터, `cursor`·`limit`은 §0-6 공통 페이징 규칙을 따름. 25번(GET /internal/service-health), 4번(canary/freshness), 40번(internal/agents/active), 51번(internal/metrics/gc-time), 53번(internal/metrics/cpu-heap)은 `X-Internal-Token` 헤더로 인증하는 `내부` 전용 문.

---

## gRPC 절 요약 (Collector OTLP 수신 3건)

3개 문 모두 포트 **4317**, **mTLS**(에이전트 클라이언트 인증서), 메서드 이름은 모두 `Export`로 동일하고 싣는 내용만 다르다. HTTP처럼 경로·쿼리 파라미터가 없고 필요한 값은 전부 메시지 안에 들어간다.

| 서비스/메서드 | 실어 나르는 것 | 요청 메시지 | 응답 메시지 | 관련 기능 |
|---|---|---|---|---|
| `TraceService/Export` (opentelemetry.proto.collector.trace.v1) | 스팬(요청이 거친 단계·시간). 콜스택/스캐터/Service map 재료 | `ExportTraceServiceRequest`: resource_spans 배열 | `ExportTraceServiceResponse` — partial_success(rejected_spans, error_message) | FN-7, FN-11, #33 |
| `MetricsService/Export` (opentelemetry.proto.collector.metrics.v1) | 지표(JVM·호스트: CPU·힙·GC). 시스템메트릭·경보 재료 | `ExportMetricsServiceRequest`: resource_metrics 배열 | `ExportMetricsServiceResponse` — partial_success(rejected_data_points) | FN-11, FN-33, FN-34 |
| `LogsService/Export` (opentelemetry.proto.collector.logs.v1) | 로그 줄. 로그 검색 재료 | `ExportLogsServiceRequest`: resource_logs 배열 | `ExportLogsServiceResponse` — partial_success(rejected_log_records). **Collector 전역 Minimum log level**(`MONIMO_COLLECTOR_LOG_MIN_LEVEL`, 기본 INFO) 미만의 severity_number 는 Kafka 에 넣기 전에 버린다(`#215`, ADR `#38` ④ · `#55` 되돌림 ③). 번호 0(미지정)은 남긴다. 비우면 끔. 버린 수는 `monimo.collector.dropped{reason=log_level,level=…}` | FN-11, #38, #55, #215, Q22 |

요청 메시지는 셋 다 3층 구조: ① `resource`(서비스명·파드) → ② `scope`(계측 라이브러리) → ③ 실제 기록(spans/metrics/log_records). Collector 는 ①만 보고도 어느 서비스·파드인지 식별.

**실패 코드**
- `UNAVAILABLE` — Collector 백프레셔/큐 참, `RetryInfo`(재시도 대기시간) 동봉 → 에이전트 재시도
- `UNAUTHENTICATED` — 인증서 없음/만료/불일치 → 재시도 안 함
- `RESOURCE_EXHAUSTED`는 사용하지 않음(OTLP 스펙상 RetryInfo 없이는 에이전트가 재시도 없이 batch 를 버리기 때문). 밀릴 때는 `UNAVAILABLE`로 통일.

**수신 후 처리**: 검증 통과분은 Kafka `raw` 토픽으로 전송. 스팬은 트레이스ID 해시로 1%만 샘플링하되, `trace_state`에 카나리 표시(`monimon=canary`)가 있으면 예외적으로 전량 통과. Watchdog 의 카나리 요청은 gRPC 문에 직접 들어오지 않고, 쇼핑몰 API 호출 시 쇼핑몰에 붙은 에이전트가 실제 요청과 같은 경로로 기록해 들어옴(에이전트 구간까지 검증하기 위함).

---

## 호출 흐름 요약

핵심 규칙: **화면은 API server 하나만 호출**하고, 신호는 항상 Collector 로 들어와 Kafka를 거쳐 ClickHouse에 쌓이며, 유일하게 거꾸로 흐르는 것은 스레드 덤프뿐이다.

1. **평소 흐름**: 에이전트(쇼핑몰에 부착된 OTel Java Agent) → gRPC 3개(4317, mTLS) → Collector(1% 샘플링, 카나리 표시는 예외) → Kafka → Ingester → ClickHouse. 화면은 API server 에게만 물어 이 데이터를 조회.
2. **Detector·Watchdog**: ClickHouse에 직접 붙지 않고, API server 의 `내부` 문 3개(`GET /api/v1/internal/service-health`, `GET /api/v1/internal/agents/active`, `GET /api/v1/internal/canary/freshness`)로만 읽음. 화면이 보는 그래프와 Detector 의 판정이 같은 계산에서 나오도록 하기 위함.
3. **Notifier**: 경보 발송은 PostgreSQL을 큐처럼 스스로 폴링해 처리. 화면에서 "이 슬랙 주소가 맞나" 테스트 버튼을 누르면 그때만 API server 가 내부 문(`POST /internal/channels/test`)으로 Notifier 에 대행 요청.
4. **역방향(유일)**: 스레드 덤프. 화면 → API server(`POST /api/v1/agents/{agentUuid}/thread-dumps`, Detector 의 CPU · HEAP · GC 경보는 `POST /api/v1/internal/thread-dumps`) → Collector 전체 팬아웃(`POST /internal/thread-dump`) → 그 파드를 실제로 들고 있는 Collector 한 대 → Extension → 같은 경로로 응답 역류. 아무도 답하지 않으면 `503 AGENT_NOT_REACHABLE`.
5. 기타 경로: API server ↔ PostgreSQL(설정·규칙·채널·사용자 쓰기, 경보 이력 읽기) / API server ↔ ClickHouse(신호 조회: 스팬·메트릭·로그·덤프) / Detector ↔ PostgreSQL(규칙 읽기·경보 이벤트 쓰기) / Notifier ↔ PostgreSQL(발송 대기 읽기·전송 이력 쓰기) / Watchdog → 쇼핑몰(카나리 가짜 주문 요청, traceparent+tracestate 카나리 표시 포함).

TOTAL_ROWS=50
