# `#302` 자기 점검에 「왜 밀렸는지」 를 싣는다 (ADR `#79`)

- 결정 : `docs/design/01-decisions.md` 의 `#79`
- 측정 : `measure.sh` → `result.tsv` (2026-12-11, 로컬 compose, 맥북 한 대)

## 1. 무엇을 바꿨나

- 자기 점검(`GET /api/v1/internal/self-check`)의 `ingester` 항목에 칸 둘을 더했다
  - `retrying_sec` : Ingester 가 못 넣고 다시 넣고 있는 묶음이 처음 실패한 뒤 흐른 초. 없으면 0
  - `retry_reason` : 그 이유. `transient`(저장소가 못 받음) · `unknown`(처음 보는 실패). 없으면 null
- 판정은 그대로다
  - `ok` 는 랙(60초)과 낡음으로만 정한다
  - 두 칸을 못 읽어도(`#300` 전 Ingester) 랙 판정은 돌고 두 칸만 null 이다
- 읽는 법

| `ok` | `retrying_sec` | `retry_reason` | 뜻 | 할 일 |
|---|---|---|---|---|
| false | 0 | null | 넣고는 있는데 느리다 | 파티션 · Ingester 를 늘린다 |
| false | 0 보다 큼 | transient | ClickHouse 가 죽었거나 안 닿는다 | ClickHouse 를 살린다 |
| false | 0 보다 큼 | unknown | 처음 보는 실패로 막혔다 | 로그를 보고 독성이면 목록에 넣는다 |
| false | null | null | 원인을 모른다 (옛 Ingester 거나 못 읽음) | Ingester 로그를 본다 |

## 2. ClickHouse 2분 정지 (`result.tsv`)

- 방법 : 지표를 초당 20개 넣는 동안 ClickHouse 를 `docker pause` 로 120초 멈추고, 5초마다 자기 점검을 불렀다
- 결과 (장애는 t=21 에 시작, t=142 에 되살림)

| t (초) | 구간 | `ok` | `age_sec` | `retrying_sec` | `retry_reason` |
|---|---|---|---|---|---|
| 0 ~ 16 | 평소 | true | 0 | 0 | 없음 |
| 21 ~ 51 | 장애 | true | 0 → 24.6 | 0 | 없음 |
| 56 | 장애 | true | 24.6 | 0.8 | transient |
| 92 | 장애 | **false** | 64.7 | 36.2 | transient |
| 137 | 장애 | false | 104.8 | 81.8 | transient |
| 147 | 되살린 뒤 5초 | false | 114.8 | 0 | 없음 |
| 153 ~ | 되살린 뒤 | true | 0 | 0 | 없음 |

- 읽는 법
  - 경보(`ok=false`)가 난 순간(t=92) 원인 칸이 이미 `transient` 36초다 : 경보와 함께 원인이 나간다
  - 원인 칸은 장애 약 35초 뒤부터 오른다
    - 멈춘 ClickHouse 는 연결은 받고 답을 안 해서, Ingester 가 응답 대기 상한(30초)을 다 기다린 뒤에야 실패로 본다
      - 상한은 `ClickHouseClientConfig.kt` 의 `socketTimeout` 기본값 30초다 (`#291`)
    - 그 전에는 「아직 실패한 적 없음」 이라 0 이다
    - ClickHouse 가 꺼진 경우(연결 거절)는 바로 실패하므로 더 빨리 오를 것이다. 재지 않았다
  - 되살린 직후 한 번(t=147)은 `ok=false` 인데 원인 칸이 0 이다
    - 묶음은 이미 들어갔고(원인 0), 랙 게이지는 10초마다 재서 아직 옛 값이다
    - 다음 회차(t=153)에 `ok=true` 가 된다

## 3. 시험

- `SelfCheckApiTest` (가짜 Ingester 관리 포트)
  - 다시 넣는 것이 없으면 0 · null
  - `raw.logs` transient 95초 · `raw.traces` unknown 10초면 95 · transient
  - 랙 20초 · 재시도 300초면 `ok=true` (판정에 안 쓴다)
  - 재시도 게이지가 없으면(404) 두 칸만 null, 랙 판정은 그대로
  - Ingester 가 죽으면 두 칸도 null
- API server 시험 전체 408건 통과

## 4. 안 한 것

- Watchdog 이 두 칸을 알림 문구에 쓰는 것 (monimo-watchdog)
- Ingester 가 여러 대일 때 원인 모으기 : 두 칸은 물어본 Ingester 가 맡은 파티션의 것만 담는다 (ADR `#79` 잃는 것 ①)
- `unknown` 이 실제로 실리는 것은 시험으로만 봤다 (진짜 ClickHouse 로 만들 방법이 없다)
- 운영(EKS)에서는 재지 않았다
