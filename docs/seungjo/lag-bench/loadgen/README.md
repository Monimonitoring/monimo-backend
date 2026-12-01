# 부하 도구 : 감시 대상 앱 인스턴스 N개인 척 (plan.md 1단계 뒷부분)

- 무엇인가
  - 쇼핑몰 실데이터를 복제해, 에이전트가 붙은 앱 인스턴스 N개가 보내는 것처럼 OTLP 를 Collector 로 보낸다
  - 컨슈머 랙 2단계(인스턴스 수를 올려 가며 랙이 생기는 지점 찾기)의 부하로 쓴다
- 상태 : 만들었고 인스턴스 50개 · 60초로 목표만큼 보내지는 것을 확인했다 (2026-11-28, 아래 「확인」)

## 파일

| 파일 | 하는 일 |
|---|---|
| `Dockerfile` | 파이썬 gRPC · OTLP · Kafka 라이브러리를 담은 이미지. 내 컴퓨터에 깔지 않으려고 컨테이너로 돌린다 |
| `capture.py` | Kafka `raw.*` 의 최근 레코드에서 쇼핑몰 서비스 넷이 보낸 것만 골라 `/templates/<신호>/<서비스>-<번호>.bin` 로 떠 둔다 |
| `register_services.sh` | 가짜 서비스 50개를 `applications` 에 등록하고 샘플링 비율을 준다 (기본 1%, 로컬 시험 DB 전용) |
| `loadgen.py` | 가짜 인스턴스 N개로 Collector 에 보낸다. 10초마다 신호별 요청/초 · 항목/초 · 바이트/초 · 실패를 기록한다 |

## 흉내 내는 방식

- 이름 : 서비스 = `shop-gateway` · `shop-order` · `shop-inventory` · `shop-payment` + `svc-005` ~ `svc-050`, 서비스마다 인스턴스 `-01` ~ `-10`
  - 가짜 서비스는 쇼핑몰 넷의 레코드 모양을 돌아가며 빌린다 (`svc-005` = gateway 모양 ...)
- 간격 : 인스턴스마다 트레이스 5초 · 로그 1초 · 메트릭 60초에 한 번, 시작 시각을 흩는다 (실제 에이전트 2.31.1 기본값)
  - 로그는 2026-11-29 까지 5초였다. 쇼핑몰에서 1.00초를 확인하고 2026-11-30 에 고쳤다 (`../ramp.md` 「로그 다시 재기」)
- 양 : 1단계 실측 단위값 (요청당 스팬 13.3 · 요청당 로그 0.67줄 · 메트릭은 원본 요청 그대로)
  - 인스턴스 하나의 초당 요청 `--req-per-instance` 기본 10 (중간 회사 5,000 ÷ 500)
- 트레이스는 실데이터의 **조각**을 쓴다
  - 조각 = 한 에이전트가 가진 한 trace 의 스팬들. 실제로도 trace 하나는 서비스마다 나뉘어 각 에이전트가 자기 몫만 보낸다
  - 조각마다 새 `trace_id` 를 줘서 Collector 1% 샘플링이 운영처럼 고르게 걸린다
- 바꾸는 칸 : `service.name` · `service.instance.id` · `trace_id` · `span_id`(같은 내용이면 insert 중복 제거에 걸려서) · 시각(보내는 순간으로)

## 실행

```bash
cd docs/seungjo/lag-bench/loadgen
docker build -t monimo-lag-loadgen:dev .
T=/tmp/monimo-lag-templates; mkdir -p $T
# 쇼핑몰에 부하를 넣는 중이거나 넣은 직후에 (k6 초당 주문 20건 등)
docker run --rm --network monimo-dev -v $T:/templates monimo-lag-loadgen:dev capture.py --per-service 5 --scan 4000
./register_services.sh && sleep 35          # Collector 가 비율을 30초마다 다시 읽는다
docker run --rm --network monimo-dev -v $T:/templates -v /tmp:/out monimo-lag-loadgen:dev \
  loadgen.py --instances 500 --duration 600 --stats /out/loadgen.tsv
```

- `--signals traces` 처럼 신호 하나만 올릴 수 있다
- 보내는 쪽이 밀리면(`--max-inflight` 초과) 기다린다 : 실패로 숨기지 않고 「목표만큼 못 넣었다」가 기록에 드러난다

## 확인 (2026-11-28, 인스턴스 50 · 60초 · 일꾼 4 · 샘플링 1%)

| | 목표 | 부하 도구가 보낸 양 | Collector · Ingester 쪽 |
|---|---|---|---|
| 트레이스 | 6,650 스팬/초 (샘플링 전) | 약 6,670 스팬/초 · 요청 10/초 | Collector 받은 스팬 약 6,670/초 · Ingester 가 받은 스팬 4,063개 = 약 1% |
| 로그 | 335 줄/초 | 약 335 줄/초 · 요청 10/초 | Ingester 약 336 줄/초 |
| 메트릭 | 요청 0.8/초 | 요청 약 0.8/초 | |

- 트레이스는 Kafka 레코드 하나에 스팬 약 8개였다 (레코드 521건 · 스팬 4,063개). 샘플링 뒤에도 남은 조각만 묶여 들어간다
- 이 규모에서는 세 토픽 다 랙 0 이었다
- 인스턴스 500개(10배)에서 도구가 목표만큼 보내는지는 2단계 첫 회에 확인한다. 모자라면 일꾼 수를 늘리거나 N분의 1 로 잰다
