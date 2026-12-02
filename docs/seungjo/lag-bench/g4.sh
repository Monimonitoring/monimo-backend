#!/usr/bin/env bash
# 컨슈머 랙 3단계 d : G4 (유실 0 · 중복 0). 부하를 넣는 동안 Ingester 를 kill -9 로 여러 번 죽였다 살린다 (#292).
#
#   TEMPLATES=... ./docs/seungjo/lag-bench/g4.sh
#
# ① 시작 전 raw.traces 끝 offset 을 적는다 ② 부하(인스턴스 INSTANCES · DURATION 초) 동안 KILLS 번, 무작위 시점에 kill -9 → 몇 초 뒤 start
# ③ 부하가 끝나면 끝 offset 을 적고 랙이 0 이 될 때까지 기다린다
# ④ 그 구간의 Kafka 레코드를 직접 풀어 스팬 (trace_id, span_id) 목록을 만든다 = 기대값
# ⑤ ClickHouse spans 와 맞춘다 : 기대한 것 중 없는 것 = 유실 · 같은 (trace_id, span_id) 가 두 줄 이상 = 중복
# raw.dlq 로 간 레코드도 센다 (유실이 아니라 옮겨진 것)
# ⑥ 보강 : 죽일 때마다 커밋 메모를 읽는다. 메모가 있으면 그 이름표의 insert 가 죽기 전에 끝났는지(query_log),
#    다시 넣었을 때 ClickHouse 가 버렸는지(DuplicatedInsertedBlocks) 를 kills.tsv 에 남긴다
set -uo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
cd "$HERE/../../.."
INSTANCES=${INSTANCES:-500}
DURATION=${DURATION:-300}
KILLS=${KILLS:-6}
DOWN_SEC=${DOWN_SEC:-5}
TEMPLATES=${TEMPLATES:?원본 폴더}
OUT=${OUT:-/tmp/monimo-lag-bench/g4-$(date +%m%d%H%M%S)}
mkdir -p "$OUT"
K() { docker exec monimo-dev-kafka-1 /opt/kafka/bin/"$@"; }
ch() { docker exec -i monimo-dev-clickhouse-1 clickhouse-client --user monimo --password monimo "$@"; }
end_offset() { K kafka-get-offsets.sh --bootstrap-server localhost:29092 --topic-partitions "$1:0" --time -1 | cut -d: -f3; }
lag() { curl -fs "http://localhost:18082/actuator/metrics/monimo.ingester.consumer.lag.records?tag=topic:raw.traces" \
  | python3 -c 'import json,sys;print(int(json.load(sys.stdin)["measurements"][0]["value"]))' 2> /dev/null || echo -1; }

# 앞 단계 랙을 먼저 비운다
for _ in $(seq 1 300); do [ "$(lag)" = 0 ] && break; sleep 1; done
start=$(end_offset raw.traces); dlq0=$(end_offset raw.dlq)
echo "== G4 · 인스턴스 $INSTANCES · ${DURATION}초 · kill -9 $KILLS 번 · raw.traces 시작 offset $start · 기록 $OUT"

docker rm -f monimo-lag-loadgen > /dev/null 2>&1
docker run -d --name monimo-lag-loadgen --network monimo-dev -v "$TEMPLATES:/templates" -v "$OUT:/out" \
  monimo-lag-loadgen:dev loadgen.py --instances "$INSTANCES" --signals traces --duration "$DURATION" --workers 6 \
  --stats /out/loadgen.tsv > /dev/null

printf 't_sec\tkill_epoch\tcommitted\tmemo\n' > "$OUT/kills.tsv"
memo() { docker run --rm --network monimo-dev -v "$HERE/loadgen:/check" monimo-lag-loadgen:dev /check/g4_memo.py 2> /dev/null | tail -1; }
now() { python3 -c 'import time;print(f"{time.time():.3f}")'; }
t0=$(date +%s)
gap=$((DURATION / (KILLS + 1)))
for i in $(seq 1 "$KILLS"); do
  # 칸마다 무작위 시점 (insert 중 · 커밋 전 등 여러 자리에 걸리게)
  target=$((gap * i - gap / 2 + RANDOM % gap))
  while [ $(($(date +%s) - t0)) -lt "$target" ]; do sleep 0.2; done
  docker kill -s KILL monimo-dev-ingester-1 > /dev/null
  ke=$(now); m=$(memo)
  printf '%s\t%s\t%s\n' "$(($(date +%s) - t0))" "$ke" "$m" >> "$OUT/kills.tsv"; echo "-- $(($(date +%s) - t0))초 kill -9 · 커밋 메모 [$m]"
  sleep "$DOWN_SEC"
  docker start monimo-dev-ingester-1 > /dev/null
done
while [ "$(docker inspect -f '{{.State.Running}}' monimo-lag-loadgen 2> /dev/null)" = true ]; do sleep 1; done
docker logs monimo-lag-loadgen > "$OUT/loadgen.log" 2>&1; docker rm -f monimo-lag-loadgen > /dev/null
end=$(end_offset raw.traces)
echo "-- 부하 끝 · 끝 offset $end · 랙 0 기다림"
for _ in $(seq 1 900); do [ "$(lag)" = 0 ] && break; sleep 1; done
sleep 5
dlq=$(( $(end_offset raw.dlq) - dlq0 ))

docker run --rm --network monimo-dev -v "$HERE/loadgen:/check" -v "$OUT:/out" monimo-lag-loadgen:dev \
  /check/g4_check.py --start "$start" --end "$end" --out /out/expected.tsv | tee "$OUT/kafka.tsv"

ch -q "DROP TABLE IF EXISTS default.g4_expected"
ch -q "CREATE TABLE default.g4_expected (trace_id String, span_id String) ENGINE = Memory"
ch -q "INSERT INTO default.g4_expected FORMAT TSV" < "$OUT/expected.tsv"
ch -q "
WITH got AS (SELECT trace_id, span_id, count() n FROM monimo.spans
             WHERE (trace_id, span_id) IN (SELECT trace_id, span_id FROM default.g4_expected) GROUP BY trace_id, span_id)
SELECT (SELECT count() FROM default.g4_expected) expected,
       (SELECT count() FROM got) found_unique,
       (SELECT count() FROM default.g4_expected) - (SELECT count() FROM got) lost,
       (SELECT sum(n) - count() FROM got) duplicate_rows,
       (SELECT countIf(n > 1) FROM got) duplicated_spans
FORMAT Vertical" | tee "$OUT/result.txt"
echo "dlq_records	$dlq" | tee -a "$OUT/result.txt"
ch -q "DROP TABLE default.g4_expected"

# ⑥ 메모가 남아 있던 종료마다 분류한다
#   insert_before_kill = 그 이름표의 insert 가 죽기 전에 끝났다 = 「insert 후 커밋 전」
#   retried · dedup_blocks = 다시 뜬 뒤 같은 이름표로 또 넣었고 ClickHouse 가 버린 블록 수
ch -q "SYSTEM FLUSH LOGS"
printf 'kill_sec\ttoken\tinsert_before_kill\tretried\tdedup_blocks\n' > "$OUT/memo.tsv"
tail -n +2 "$OUT/kills.tsv" | while IFS=$'\t' read -r sec ke off m; do
  [ -z "$m" ] && continue
  tok="raw.traces-0-$off-${m#end=}"
  r=$(ch -q "SELECT countIf(toFloat64(event_time_microseconds) < $ke), countIf(toFloat64(event_time_microseconds) >= $ke),
        sumIf(ProfileEvents['DuplicatedInsertedBlocks'], toFloat64(event_time_microseconds) >= $ke)
      FROM system.query_log WHERE type = 'QueryFinish' AND Settings['insert_deduplication_token'] = '$tok' FORMAT TSV" < /dev/null)
  printf '%s\t%s\t%s\n' "$sec" "$tok" "$r" >> "$OUT/memo.tsv"
done
kills=$(($(wc -l < "$OUT/kills.tsv") - 1)); memos=$(($(wc -l < "$OUT/memo.tsv") - 1))
hit=$(awk -F'\t' 'NR>1 && $3>0' "$OUT/memo.tsv" | wc -l | tr -d ' ')
echo "kills $kills · 메모 남음 $memos · insert 후 커밋 전 $hit" | tee -a "$OUT/result.txt"
column -t -s $'\t' "$OUT/memo.tsv"
echo "== 끝 : $OUT"
