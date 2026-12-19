# 조회 부하 측정 (#289)

조회 API 가 기간별로 ClickHouse 에서 얼마나 읽고 얼마나 걸리는지 잰다. 읽을 행 수 상한(30억 행)과 시간 상한(30초)의 근거

## 조건

- 맥 Docker 10코어 · 10GB, ClickHouse 컨테이너에 3코어 · 8GB 한도 (`docker update --cpus 3 --memory 8g --memory-swap 8g`, 운영 데이터 노드 t4g.xlarge 몫)
- 데이터 : 쇼핑몰 서버 500대 7일치, 서비스 이름 `bench-*` 넷 (서비스마다 파드 125대)

| 신호 | 기준 | 7일 |
|---|---|---|
| 트레이스 | 초당 요청 5,000건 × Collector 샘플링 1% (요청 모양은 `scripts/seed` 의 가짜 신호) | 스팬 2.27억 |
| 로그 | 요청당 0.67줄, 샘플링 없음 (초당 3,350줄) | 20.3억 줄 |
| 지표 | 파드 500대 × 13줄 × 60초 | 6,576만 줄 |

## 돌리는 법

```bash
docker compose --profile api-server up -d --build --wait
docker update --cpus 3 --memory 8g --memory-swap 8g monimo-dev-clickhouse-1
# PG applications 에 bench-gateway · bench-order · bench-inventory · bench-payment 를 넣는다 (없으면 조회가 404)
cd docs/query-bench
docker exec monimo-dev-clickhouse-1 clickhouse-client --user monimo --password monimo -q "SELECT toStartOfMinute(now())" > anchor.txt
for d in 0 1 2 3 4 5 6; do ANCHOR="$(cat anchor.txt)" ./gen-day.sh $d; done   # 하루 6 ~ 8분
python3 bench.py --label idle --reps 5
python3 summarize.py results/idle.tsv
```

- 쓰기 부하 중 측정은 측정 범위 밖(`./gen-day.sh 10`)에 하루치를 넣으면서 `bench.py` 를 돌렸다 (ClickHouse CPU 평균 2.5코어)
- `bench.py` 는 호출 시작 · 끝 사이에 HTTP 로 들어온 ClickHouse 쿼리를 묶는다. 재는 동안 다른 조회(화면 · Detector)를 띄우지 않는다
- 지울 때 : 표마다 `ALTER TABLE ... DELETE WHERE service_name LIKE 'bench-%'` (`server_map_1m` 은 `caller_service`)

## 결과 파일

| 파일 | 조건 |
|---|---|
| `idle-1h24h` · `load-1h24h` | 하루치만 있을 때 1시간 · 하루, 쓰기 부하 없음 · 있음 |
| `idle-7d` · `load-7d` | 7일치, 모든 기간, 쓰기 부하 없음 · 있음 |
| `limit-real` | 상한 30억 행으로 모든 조회 2번씩 (전부 정상) |
| `limit-scaled` | 상한 1.5억 행(목표 규모 20배 흉내)으로 7일 3번씩 (로그 7일 둘만 422) |

## 한계

- 데이터는 쇼핑몰 모양을 본뜬 가짜다. 같은 모양이 반복돼 압축이 실제보다 유리할 수 있다
- 쓰기 부하는 수집 경로(Kafka · Ingester)가 아니라 ClickHouse 에 직접 넣어 흉내 냈다
- 동시 조회는 재지 않았다
