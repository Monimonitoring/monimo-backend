# 5단계 : 묶음 크기 × 파티션 · Ingester 한 대는 어디까지 버티나 (#312)

- 무엇인가 : 묶음(한 번에 꺼내 한 번에 넣는 레코드 수)을 키우고, 세 신호를 동시에 넣으며 **파티션 수 · Ingester 대수마다 버티는 최대 인스턴스** 를 잰다
- 상태 : 세 번 쟀다 (2026-12-12 ~ 13, 로컬 compose 한 대)
- 결정 (ADR `#82`)
  - 묶음 : `max-poll-records` 5000 · `fetch.min.bytes` 4MB · `fetch.max.wait` 500ms · `max.partition.fetch.bytes` 16MiB
  - 파티션 : `raw.logs` 3 · `raw.traces` 1 · `raw.metrics` 1 (`#81` 의 logs 6 을 바꾼다)
  - `concurrency` 3
  - Ingester 한 대(CPU 2 · 메모리 4g)로 인스턴스 7500 까지. 넘으면 Ingester 를 늘리고 **traces 파티션도 대수만큼** 늘린다
- 도구
  - `sweep.sh` : 파티션 수 × 묶음 설정, Ingester 한도 없음
  - `limit-sweep.sh` : Ingester 에 한도를 걸고 A(logs 파티션) → B(traces 파티션) → C(2대)를 이어서 잰다. 경계 단계는 3회
  - `batch.sh` : 같은 단계를 여러 회 반복
  - `ramp.sh` · `ramp_summary.py` : Ingester 여러 대 · 힙 · GC · 재시작 칸을 더했다
- 원본 : `results/2026-12-12/batch*` · `results/2026-12-13/{sweep,limit,limit-c-traces2}/` (`plan.tsv` · `choice.txt` · 회차마다 `summary.txt`)

## 조건

- 세 신호를 동시에 넣는다 (`replay.py`, Collector 를 건너뛴다)

  | 토픽 | 인스턴스당 레코드/초 | 10,000 일 때 |
  |---|---|---|
  | `raw.logs` | 1.0 | 10,000 |
  | `raw.traces` | 0.171 | 1,710 |
  | `raw.metrics` | 0.0182 | 182 |

- 단계마다 180초. 단계 사이에 오프셋을 끝으로 옮기고 ClickHouse 표를 비운다
  - 모든 단계가 빈 표에서 시작해 실제보다 머지 부담이 조금 가볍다
- 판정 : 랙 시간 p95 5초 이하 · 밀린 양 기울기가 넣는 양의 1% 이하 (`#310` 의 0.05건/초는 너무 예민했다)
- 맥 · Docker 디스크가 30GB 아래면 멈춘다 (2026-12-12 디스크가 차서 ClickHouse 파트가 깨진 회차는 `batch-final-diskfull/` 에 남기고 버렸다)

## 1. 묶음 설정 고르기 (한도 없음, `sweep.sh`)

| 설정 | poll · min · wait · 파티션 fetch | 결과 |
|---|---|---|
| base | 500 · 1B · 500ms · 1MiB | 파티션 1 · 10000 에서 logs 랙 p95 73 ~ 85초. CH 머지 약 3,300 ~ 3,900 |
| **mid4m-500ms** | 5000 · 4MB · 500ms · 16MiB | 버틴 한계는 1s 와 같다. metrics 지연 약 0.6초 |
| min4m-1s | 5000 · 4MB · 1s · 16MiB | 버틴 한계는 같고 insert · 머지 · CH CPU 가 낮다. metrics 지연 약 1.2초 |

| logs 파티션 | mid4m-500ms | min4m-1s | 처음 무너진 신호 |
|---|---|---|---|
| 1 | 12500 | 12500 | 15000 에서 logs |
| 2 | 12500 | 12500 | traces |
| 3 | 15000 | 15000 | 17500 에서 세 신호 모두 |
| 6 | 12500 | 12500 | traces (logs 는 20000 까지) |

- 이때 Ingester 는 힙 약 4.9GB · GC 18 ~ 33초 · CPU 약 260% 를 썼다
  - EKS 노드(t4g.large, 2 vCPU · 8GB)에서 한 파드에 줄 수 없는 양이라 한도를 걸고 다시 쟀다

## 2. 한도를 걸고 (`limit-sweep.sh`, 대당 CPU 2 · 메모리 4g · `-XX:MaxRAMPercentage=75`)

- `concurrency` = ⌈max(logs 파티션, traces 파티션) ÷ 대수⌉

| 단계 | 조건 | 세 신호 다 버틴 최대 | 고른 것 |
|---|---|---|---|
| A | logs 3 · traces 1 | 7500 (3/3) | **logs 3** |
| A | logs 6 · traces 1 | 5000 (7500 은 1/3) | |
| B | logs 3 · traces 1 | 7500 (3/3) | **traces 1** |
| B | logs 3 · traces 2 | 7500 (1/3) | |
| B | logs 3 · traces 3 | 5000 | |
| C | 2대 · logs 3 · traces 1 | 7500 (10000 은 3회 모두 무너짐) | |
| C2 | 2대 · logs 3 · traces 2 | **10000 (3/3)** · 12500 은 2/3 무너짐 | |

- 한 대 안에서는 파티션을 늘려도 좋아지지 않았다
  - 스레드만 늘어 CPU 2개를 더 잘게 나눠 쓰고, 묶음이 작아져 insert 가 늘어난다
- C 에서 2대가 소용없던 이유 (10000 · r1)
  - traces 파티션이 1개라 traces 는 한 대만 읽는다 : traces 랙 p95 77초 · 3분 동안 insert 3번
  - ClickHouse CPU 219% · logs insert p95 463ms (1대 · 7500 은 102% · 134ms)
  - Ingester 는 한도에 닿지 않았다 : CPU 160% + 132% · 힙 1914 + 2167 MiB
- C2 에서 오른 이유 : 두 대가 traces 파티션을 하나씩 나눠 읽었다
  - 10000 · r1 랙 p95 : logs 4.4초 · traces 4.2초 · metrics 1.5초
  - 12500 에서는 ClickHouse CPU 228% · insert p95 335ms · GC 71초
- 재시작(OOM) : 모든 단계 0번
- Kafka CPU 36 ~ 80% : 병목이 아니었다

## 한계 (적어 둔다)

- 맥 한 대에 Kafka · Ingester · ClickHouse · 부하 도구가 같이 있다
  - 두 번째 Ingester 가 CH · Kafka 와 CPU 를 다툰다. 대수를 늘리는 효과는 EKS 에서 노드를 나눠야 제대로 보인다
- Collector 제외 · 같은 레코드 반복 · 고른 속도라 절대 수치가 아니다
- 한도 없는 측정(1절)은 단계마다 1회라 p3 15000 과 p6 12500 차이는 흔들림일 수 있다
- 묶음이 5000 이 되어 쪼개기 한도 `MAX_PIECES`(500)가 묶음 크기보다 작다 : 아래 「잃는 것」

## 잃는 것

- 데이터가 최대 500ms 늦게 들어간다 (적은 토픽은 거의 매번 다 기다린다)
- 묶음 하나가 최대 5000 레코드라 죽었을 때 다시 읽는 양이 10배다 (중복은 이름표로 막는다, `#292`)
- `MAX_PIECES` 500 이 묶음 5000 보다 작다
  - ClickHouse 가 묶음 안의 나쁜 줄을 거절하면 500 조각까지만 쪼개고, 그 뒤 거절된 조각은 통째로 `raw.dlq` 로 간다
  - 끝까지 쪼개면(5000) 최악 insert 약 1만 번 · 10분 이상이라 올리지 않았다 (500 일 때 999번 · 60.9초, `#300`)
  - 나쁜 줄이 여럿 흩어진 큰 묶음에서만 멀쩡한 줄이 `raw.dlq` 로 갈 수 있다 (AGENTS §6)
