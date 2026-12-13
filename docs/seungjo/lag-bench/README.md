# 컨슈머 랙 장애 주입 (ADR `#75`)

> 다른 측정 : 신호별 랙이 언제 생기나 [`ramp.md`](ramp.md) · 토픽마다 파티션 몇 개 [`partition.md`](partition.md) (`#310`, ADR `#81`) · 묶음 크기와 Ingester 한 대의 한계 [`batch.md`](batch.md) (`#312`, ADR `#82`)

- 무엇인가
  - 일정한 부하를 넣는 동안 장애를 하나 넣고, **랙이 언제 생기고 · 얼마나 커지고 · 되살린 뒤 언제 따라잡는지** 잰다
  - 경보(자기 점검 `ok=false`)는 참고로만 남긴다. 그 시점은 기준값(120초)이 정하는 숫자라 결과의 중심이 아니다
- 상태 : **두 칸 각 3회 쟀다** (2026-11-28, 로컬 compose · 초당 지표 20 · 장애 180초). 결과는 아래 「결과」
- before
  - 이 변경 전에는 랙을 볼 숫자 자체가 없었다. Ingester 가 막혀도 언제부터 · 얼마나 밀렸는지 알 길이 없었다

## 결과 (2026-11-28)

| 칸 | 회차 | 랙이 생김 | 장애 끝 무렵 | 따라잡음 | (참고) 자기 점검 |
|---|---|---|---|---|---|
| `pause-clickhouse` | 1 | 6초 | 87건 · 175초 | 7초 | 127초에 ok=false |
| | 2 | 12초 | 86건 · 171초 | 12초 | 122초 |
| | 3 | 10초 | 90건 · 173초 | 9초 | 128초 |
| `stop-ingester` | 1 | (꺼져서 숫자 없음) | 다시 켠 뒤 76건 · 190초 | 22초 | 바로 unreachable |
| | 2 | | 76건 · 187초 | 21초 | 바로 unreachable |
| | 3 | | 77건 · 190초 | 21초 | 바로 unreachable |

- 세 회차 모두 평소 구간의 밀린 시간이 0초였고 자기 점검도 전부 ok 였다 (잘못 울린 적 없음)
- `pause-clickhouse`
  - 랙은 장애 뒤 6 ~ 12초에 보였다. 대부분이 **재는 주기(10초)** 다 : 처리는 멈춘 순간부터 끊긴다
  - 밀린 시간이 장애 동안 1초에 1초씩 늘었다 (40초 시점 5초 → 200초 시점 165초). 처리가 완전히 끊겼다는 뜻이다
  - 레코드는 180초에 86 ~ 90건(초당 약 0.5건) : 지표 20개가 레코드 20건이 아니다. Kafka 레코드는 OTLP 요청 하나라 telemetrygen 이 약 2초에 한 번 모아 보낸다. 그래서 판정은 레코드 수가 아니라 시간으로 한다
  - 되살린 뒤 7 ~ 12초에 다 따라잡았다
  - 랙을 재는 쪽(`refresh.age`)은 장애 내내 4초 안팎이었다 : 리스너가 멈춰도 숫자가 얼지 않는다
- `stop-ingester`
  - 따라잡음 21 ~ 22초 중 대부분은 **Ingester 가 켜지는 시간**이다. 켜진 뒤 첫 측정에 76건이 보였고 다음 측정(10초 뒤)에 0 이었다
- 버린 회차 둘 (`results/2026-11-28/summary.tsv` 에는 남아 있다)
  - `stop-ingester` 첫 회 : 다시 켠 직후 1초 동안 게이지가 「랙 0」으로 보였다. 코드를 고쳤다 (처음 한 번 잴 때까지 랙 게이지를 만들지 않는다, ADR `#75` ③)
  - `stop-ingester` 둘째 회 : 이미지를 다시 빌드하자마자 돌려 평소 구간이 오염됐다(4건 · 11초). 시작 전에 랙 0 을 기다리게 고쳤다

## 무엇을 재나

| 지표 | 뜻 | 파일 · 칸 |
|---|---|---|
| 평소 밀린 시간 | 장애 전 구간에서 나온 가장 큰 `lag.age`. 부하가 계속 들어와 0 이 아닐 수 있다 | `summary.tsv` `baseline_age_sec` |
| 랙이 생김 | 장애를 넣은 뒤 `lag.age` 가 평소보다 1초 넘게 커진 첫 시점 | `onset_sec` |
| 장애 끝 무렵 크기 | 되살리기 직전 밀린 레코드 수 · 초 | `end_records` · `end_age_sec` |
| 따라잡음 | 되살린 뒤 `lag.age` 가 평소 수준으로 돌아온 첫 시점 | `caught_up_sec` |
| 가장 컸던 랙 | 전 구간의 최대 레코드 수 · 초 | `max_lag_records` · `max_lag_age_sec` |
| (참고) 자기 점검 | 장애 뒤 처음 `ok=false` 가 된 시점과 `error` | `check_false_sec` · `check_errors` |
| 1초 기록 | 랙 레코드 · 랙 초 · `refresh.age` · 자기 점검 결과 | `lag-<MODE>-<시각>.tsv` |

- 평소 구간에 자기 점검이 한 번이라도 `ok=false` 면 그 회차는 결과로 쓰지 않는다 (`before_all_ok`)
- 게이지를 못 읽은 칸은 빈 칸으로 남긴다. 0 으로 치지 않는다 (「못 읽음」 과 「0」 은 다르다)
- 랙은 10초마다 잰다. 그래서 「랙이 생김」은 최대 10초 늦게 보인다

## 칸

| MODE | 넣는 장애 | 기대 |
|---|---|---|
| `pause-clickhouse` | `docker compose pause clickhouse` | Ingester 가 insert 를 붙잡고 기다려 랙이 장애 시점부터 늘어난다. 되살리면 쌓인 것을 비운다 |
| `stop-ingester` | `docker compose stop ingester` | 게이지 자체를 못 읽는다(빈 칸). 다시 켜면 그동안 쌓인 것부터 읽는다 |

- 부하는 메트릭으로 넣는다 (telemetrygen, 기본 초당 20)
  - 트레이스는 Collector 가 샘플링해서(ADR `#47`) 넣은 만큼 Kafka 에 안 간다
- 기본 길이 : 평소 30초 → 장애 180초 → 회복 120초

## 실행

```bash
docker network create monimo-dev   # 처음 한 번
docker compose --profile collector --profile ingester --profile api-server up -d --wait --build
MODE=pause-clickhouse ./docs/seungjo/lag-bench/lag_fault.sh
MODE=stop-ingester ./docs/seungjo/lag-bench/lag_fault.sh
# 바꿀 수 있는 것 : RATE · BEFORE · FAULT · AFTER · OUT (기본 /tmp/monimo-lag-bench)
```

- 끝나면 (중간에 실패해도) ClickHouse 를 되살리고 Ingester 를 다시 켜고 부하 컨테이너를 지운다
- Collector 가 TLS 면(`COLLECTOR_TLS_CLIENT_AUTH` 가 `none` 이 아니면) 멈춘다. 평문 부하만 넣는다

## 이 실험의 한계 (결과를 쓸 때 같이 적는다)

- 로컬 한 대다. 운영 수치가 아니다
- 시간 랙은 Collector 시계 기준이다 (Kafka 레코드 CreateTime)
- `stop-ingester` 는 Ingester 가 랙을 재는 쪽이라 꺼진 동안 숫자가 없다. 그 칸은 「다시 켠 뒤 따라잡는 시간」만 본다
