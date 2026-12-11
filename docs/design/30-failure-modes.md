# 고장 나면 어떻게 되나 (수집 경로)

> 파이프라인의 각 칸이 죽었을 때 **데이터가 어떻게 되고, 우리가 그걸 어떻게 알아채는가**.
> 결정 로그(`01-decisions.md`)는 "왜 그렇게 정했나" 를 적고, 이 문서는 "그래서 고장 나면 어떻게 되나" 를 적는다.
>
> 적힌 것은 **코드에서 확인했거나 직접 깨뜨려 본 것**이다. 확인하지 않은 것은 그렇다고 표시했다.
> 수집 경로(에이전트 → Collector → Kafka → Ingester → ClickHouse)만 다룬다. 조회 · 알림은 각 파트 문서에.

## 한눈에

```
쇼핑몰 앱            Collector              Kafka            Ingester        ClickHouse
(OTel Agent)  ──▶  :4317 gRPC  ──▶  raw.<신호> 셋  ──▶  @KafkaListener 셋 ──▶  spans 등
     ①                 ②               ③                  ④                 ⑤
                                                              └──▶ PostgreSQL (agents)
                                                                       ⑥
```

| 무엇이 죽으면 | 어떻게 되나 | 어떻게 알아채나 |
|---|---|---|
| ① 쇼핑몰 앱 · 에이전트 | 그 앱의 신호가 끊긴다. 에이전트 버퍼에 있던 것은 사라진다 | **직접은 못 본다.** 에이전트 내부 지표(버린 건수 · 버퍼 점유율)는 OTel 안쪽이라 우리가 만들 수 없다(ADR `#33`). Watchdog 카나리가 쇼핑몰을 직접 불러 간접 확인한다(ADR `#41`). Detector 의 `AGENT_DOWN` 규칙(`last_seen_at` 부재)도 걸린다 |
| ①-1 에이전트 신분증 (`#159` · ADR `#64`) | Collector 가 `optional` · `require` 로 켜져 있을 때 **신호가 어느 날 조용히 끊기면 가장 먼저 신분증 기간이 지났는지 본다.** 신분증 5년 · 기관 10년이고 갱신은 자동이 아니다 : `certs/` 를 지우고 compose 를 다시 켜 새로 만든 뒤 Collector 와 에이전트를 **재시작**한다(파일은 기동 때 한 번만 읽는다). Collector 쪽 파일이 없거나 못 읽으면 Collector 가 **기동하지 않는다**(평문으로 대신 뜨지 않는다) | Collector `agents{auth=mtls}` 가 쇼핑몰 수보다 작다. 에이전트 로그 `Failed to export spans`. Collector 기동 로그 `OTLP gRPC 수신 시작 ... 손님 신분증 요구 REQUIRE ...` 의 경로. 거절 자체는 악수 단계라 Collector 가 세지 못한다 |
| ② Collector | 에이전트가 gRPC 연결에 실패한다. 데이터는 **에이전트 버퍼에 쌓였다가** Collector 가 돌아오면 다시 온다. 버퍼가 넘치면 거기서 사라진다 | Watchdog 카나리. **Collector 자체 probe 는 아직 없다**(`AGENTS.md` §6) |
| ③ Kafka | Collector 가 `acks=all` 이라 저장이 끝나기 전에는 성공을 답하지 않는다. 실패하면 gRPC **`UNAVAILABLE`** 로 돌려보내 **에이전트가 같은 배치를 다시 보낸다.** 받은 척하고 버리지 않는다. **다만 그 응답에 닿으려면 발행이 빠르게 실패해야 한다**(`#191`) : 토픽이 없을 때는 `UNKNOWN_TOPIC_OR_PARTITION` 으로 바로 실패해 `UNAVAILABLE` 이 돌아가지만, 브로커가 죽거나 디스크가 가득 차면 생산자가 `delivery.timeout.ms`(기본 2분)까지 재시도하며 블록한다. 그 전에 보낸 쪽 시간 제한(에이전트 기본 30초)이 먼저 끊어 **에이전트가 받는 것은 `DeadlineExceeded`** 다. 어느 쪽이든 에이전트가 다시 보내지만, 응답이 없는 쪽은 30초를 기다리므로 그만큼 큐가 더 찬다 | 에이전트 쪽 재시도 로그. Collector 수신 카운터는 오르는데 Ingester 소비 카운터가 안 오른다 (`check-pipeline.sh`) |
| ④ Ingester | Kafka 가 메시지를 들고 있다. 돌아오면 오프셋부터 이어서 읽는다. **유실 없음**. 중복도 **같은 자리 재처리는 막았다**(`#187` · ADR `#67`) : ClickHouse 가 최근 들어온 batch 의 지문을 표마다 기억해 다시 오면 버린다(표 열 군데 · 창 100). 커밋 폭도 레코드 단위로 줄여(`ack-mode: RECORD`) 사고 때 다시 들어가는 양이 최대 500 레코드에서 1 레코드가 됐다. 실측 에러율 10% → **10%**(기억을 끄면 18.18% 로 재현된다). **아직 못 막는 것 셋** : 같은 스팬이 새 오프셋으로 다시 온 경우 · 기억에서 밀려 나간 뒤의 재처리(`raw.dlq` 되넣기) · `peer_service` 가 재처리 사이에 바뀌어 지문이 달라진 경우(재현됨). 그 셋의 해법은 원본에서 다시 집계하는 것뿐이고 지금은 **손 절차**다(`docs/kafka-reprocess/experiments/reaggregate_window.sh`) | `check-pipeline.sh` 의 수신 수 ↔ 소비 수 대조 + **원본 ↔ 집계 중복 대조**(`#187`, 대표 세 쌍으로 연쇄 2단까지). **probe 는 아직 없다** |
| ⑤ ClickHouse | **되살면 유실 없음**(`#96` · ADR `#51` · `#300` · ADR `#78`). Ingester 가 pause 로 기다리며(2초 → 4초 → ... → 30초마다) **들어갈 때까지** 다시 넣고, 되살면 그 자리부터 이어 넣는다. 못 넣은 것은 `raw.dlq` 로 가지 않고 Kafka 에 남는다(7일. `#300` 전에는 10분 뒤 묶음째 `raw.dlq` 로 갔다). 데이터가 틀린 메시지(파싱 실패 · `117` 등)만 재시도 없이 바로 `raw.dlq` | Ingester 로그의 `Host 'clickhouse:8123' unknown` 반복(재시도 중) · `raw-N@M → raw.dlq (reason=...)` (DLQ 로 감). 지표 `monimo.ingester.dlq{reason}` · 막힌 시간 `monimo.ingester.retry.waiting.seconds{topic,reason}`(`#300`). `check-pipeline.sh` 가 숫자가 안 맞으면 DLQ 건수를 읽어 알려 준다. **자동 알림은 아직 없다** |
| ⑥ PostgreSQL | ClickHouse 적재는 **이미 끝나 있다.** 파드 등록만 실패하고 메시지 처리는 멈추지 않는다. `peer_service` 는 안 채워져 Service map 에 `EXTERNAL` 로 보인다(틀린 간선보다 낫다) | `monimo.ingester.agents{outcome=...}` 카운터, 경고 로그 |

## ⑤ 는 고쳤다 (`#96` · ADR `#51`)

**2026-10-04 에 깨뜨려 보고 유실을 찾았고, 2026-10-06 에 고쳐서 다시 깨뜨려 봤다.**

| | 2026-10-04 (고치기 전) | 2026-10-06 (고친 뒤) |
|---|---|---|
| ClickHouse 정지 중 스팬 4개 전송 → 되살림 | `spans` **226,417 그대로** | `spans` **226,421 → 226,425 (+4)** |
| 정지 중 로그 | `Backoff FixedBackOff{interval=0, currentAttempts=10, maxAttempts=9} exhausted` | `exhausted` **0건.** `Host 'clickhouse:8123' unknown` WARN 3건(0 · 2 · 6초 = 2초 → 4초 → 8초) |
| 리밸런스 | : | **0건** |

고치기 전의 원인은 **설정을 안 해서 스프링 기본값(`SeekUtils.DEFAULT_BACK_OFF = FixedBackOff(0, 9)`)이 적용된 것**이었다. 간격 0초로 10번(약 4초) 시도하고 오프셋을 넘겼다.

고친 방식은 ADR `#34` 를 **글자대로 "실패하면 DLQ" 로 구현하지 않았다.** 조사한 다섯 파이프라인(Kafka Connect · OTel Collector · SigNoz · Debezium · Flink) 중 sink 장애를 DLQ 로 보내는 곳이 하나도 없었다. DLQ 는 "데이터가 틀렸음" 전용이고, 저장소가 죽은 것은 **기다린다** :

```
적재 실패
  ├─ 데이터가 틀렸다 (protobuf 못 풂 · 117 · 27 · 53 · 41 · 72 · 319)  → 재시도 0회 → raw.dlq
  ├─ 저장소가 닿지 않는다 · 디스크 꽉 참 등                            → pause 로 기다리며 들어갈 때까지 다시 넣는다
  └─ 모르는 실패                                                      → 위와 같다 (지표의 reason=unknown 으로 구별)
```

**`#300`(ADR `#78`)이 바꾼 것** : 처음(`#96`)에는 아래 둘이 10분 · 1분을 버틴 뒤 `raw.dlq` 로 갔다. 묶음 insert(`#292`) 뒤로는 그 단위가 묶음 하나(최대 500 레코드)라 긴 장애에 멀쩡한 데이터가 `raw.dlq` 로 갔다. 지금은 시간 한도가 없고, 막힌 것은 컨슈머 랙 자기 점검(60초)이 알린다.

pause 는 `poll()` 을 계속 돌리므로 `max.poll.interval.ms`(5분) 천장에 걸리지 않는다. 선택지 비교 · 질문 31개 · 결정 프롬프트 원문은 [`../seungjo/96-raw-dlq/`](../seungjo/96-raw-dlq/README.md).

**되넣는 잡은 `#195`(ADR `#71`)로 생겼다** : `docker compose run --rm dlq-reprocess` 로 **사람이 부른다**(Ingester 와 같은 이미지 · 프로필 하나). 머리말 셋만 가져가고 독성은 건너뛰며 `x-dlq-attempt` 가 3 에 닿으면 멈추고 커밋하지 않는다. 깊이는 `check-pipeline.sh` 가 그 그룹의 lag 으로 읽는다. 쿠버네티스가 생기면 같은 이미지 · 같은 환경변수가 Job 의 `command` 가 된다(ADR `#34`).

**아직 남은 것 둘** : ① DLQ 에 쌓이는 것을 **알리는 경보**가 없다(점검 스크립트를 사람이 돌려야 본다) ② 되넣은 구간의 **경보 판정을 다시 하는 길**이 없다. Detector 는 30초 전에 끝난 칸만 보고 과거 버킷을 `OUT_OF_ORDER_BUCKET` 으로 무시하는데, DLQ 에 도착하는 데만 최소 1분에서 10분이라 구조적으로 못 이긴다. 되넣기가 지키는 것은 **경보가 아니라 기록**이다(ADR `#71` 채택 ⑨).

`#195` 가 되넣기를 실제로 돌려 보고 넷을 쟀다([`../seungjo/195-dlq-reprocess/research.md`](../seungjo/195-dlq-reprocess/research.md) 2절) : ① 되넣으면 돌아온다 ② 두 번 돌려도 중복이 안 생긴다(`#187` 의 기억이 블록을 버린다) ③ **되넣기로 집계는 못 고친다** : 원본에 줄이 있으면 블록이 버려지고 `deduplicate_blocks_in_dependent_materialized_views = 1` 때문에 MV 가 아예 안 돈다. 즉 부분 쓰기(원본 O · 집계 X)는 되넣기로 영원히 안 메워지고 **재집계가 같이 있어야 한다** ④ 머리말은 `x-dlq-attempt` · `x-dlq-reason` · `network.peer.address` 만 가져간다(첫째를 버리면 횟수가 매번 1 로 돌아간다). 깊이는 끝 오프셋이 아니라 **그 잡 그룹의 lag** 이라 잡이 생기기 전에는 셀 수 없다.

## 아직 답하지 못하는 것

`02-open-questions.md` 로 올릴 것들이다.

| 질문 | 왜 비어 있나 |
|---|---|
| **~~ClickHouse 디스크가 가득 차면~~** (`#191` 로 답함) | **살아서 거절한다** : `Code: 243 NOT_ENOUGH_SPACE`. 끊김(⑤)과 달리 서버가 응답하고 코드를 준다. 우리 분류가 `transient` 로 보고(그 코드가 이미 목록에 있었다) 2 → 4 → 8 → 16 → 30초마다 들어갈 때까지 재시도한다 = **유실 아님**(`#300` 전에는 10분 뒤 `raw.dlq`). 100% 가 되기 전에 거절한다 : 넣을 양만큼 미리 예약하므로 83% 에서 100MiB 예약이 거절됐다. 그래서 포화는 전부 실패가 아니라 **적재 크기에 따라 띄엄띄엄 실패**로 시작한다 |
| **~~Kafka 디스크가 가득 차면~~** (`#191` 로 답함) | **브로커가 스스로 죽는다.** 쓰기 시도에 `KAFKA_STORAGE_ERROR` 를 돌려주고 생산자는 거의 무한 재시도하는데(`retries` 기본값이 `Integer.MAX_VALUE`), 브로커가 `Shutdown broker because all log dirs have failed` 로 종료한다. 즉 **포화가 끊김(③)으로 바뀐다.** 그리고 그때 보낸 쪽이 받는 것은 `UNAVAILABLE` 이 **아니라** `DeadlineExceeded` 다 : Collector 는 `Bootstrap broker disconnected` 를 반복하며 응답을 주지 않고, 끝내는 쪽은 보낸 쪽의 시간 제한이다(에이전트 기본 30초). `UNAVAILABLE` 은 **토픽이 없을 때**(빠르게 실패)의 이야기였다 |
| **~~에이전트 버퍼 크기 · 재시도 횟수~~** (`#191` 로 답함) | 우리가 쓰는 jar(`2.31.1`)의 상수를 직접 읽었다 : 스팬 큐 **2048** · 한 batch 512 · 주기 5초 · 전송 제한 30초. 로그는 같고 주기만 1초. **지표는 큐가 없다**(주기분이 그냥 사라진다). 재전송은 최대 5회 · 1초 시작 · 상한 5초 · 배수 1.5. 실측 : Collector 50초 중단에 스팬 약 19,860개 중 **2,084개만 살아 왔다(89.5% 유실)**. 큐 2048 은 **상한**이고 내보내려다 실패한 batch 는 큐 밖에서 사라지므로 실제 생존분은 더 적다 |
| Collector 가 **여러 대**일 때 | 지금은 1대 기준이다. 샘플링은 trace ID 해시라 대수와 무관하지만, 명령 채널 팬아웃은 10대 초과 시 재검토 대상(ADR `#31`) |
| 디스크가 차 가는 것을 **미리 아는 장치** | 없다. 포화 거동은 알았지만 경보가 없어 터질 때까지 모른다. 배포 단계 몫이다 (ADR `#69` 되돌림 ①) |

## 근거

| 주장 | 어디서 확인했나 |
|---|---|
| `acks=all` | `collector/src/main/resources/application.yml` |
| 실패 시 `UNAVAILABLE` 반환 | `collector/.../inbound/otlp/OtlpResponder.kt` |
| 적재 실패 시 세 단으로 갈라 기다리거나 DLQ | `ingester/.../inbound/kafka/RawErrorHandlerConfig.kt` · `FailureClassifier.kt` · `application.yml` 의 `monimo.ingester.retry.*`. 고치기 전(10회 뒤 건너뜀)과 뒤(+4) 둘 다 직접 재현 (위 ⑤) |
| PG 실패가 적재를 막지 않음 | `ingester/.../inbound/kafka/RawConsumer.kt` 의 `agentRegistry.register` 가 `save` **뒤**, 어댑터가 예외를 삼킨다 |
| 수신 ↔ 소비 대조 | `scripts/check-pipeline.sh` (CI `dev-infra` 가 매 PR 실행) |
| DLQ 설계 | ADR `#34` |
| 에이전트 내부 지표를 못 만듦 | ADR `#33` "빠지는 것" |

## 같이 보는 것

- 결정 기록 : [`01-decisions.md`](01-decisions.md)
- 미해결 질문 : [`02-open-questions.md`](02-open-questions.md)
- 선택지 비교 · 출처 · 프롬프트 : [`../seungjo/`](../seungjo/README.md)
- 지금 막혀 있는 것 : [`AGENTS.md`](../../AGENTS.md) §6
